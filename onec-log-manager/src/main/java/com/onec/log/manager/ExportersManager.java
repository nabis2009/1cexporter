package com.onec.log.manager;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.manager.reader.EventLogReaderAdapter;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.PoisonPositions;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.exception.ConversionInterruptedException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.exporter.EventLogExporter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.StorageDestinationResolver;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.parser.reader.ParserMetrics;

import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public class ExportersManager implements SmartLifecycle, AutoCloseable, ManagerGaugeSource {

    private static final Logger logger = LoggerFactory.getLogger(ExportersManager.class);

    private static final int DEFAULT_MAX_CONCURRENT_EXPORTERS = 3;
    private static final int SEMAPHORE_ACQUIRE_TIMEOUT_SEC = 5;
    private static final int SLEEP_CHECK_INTERVAL_MS = 200;
    // Consecutive session restarts that time out on the SAME event position before it is
    // classified as a poison record and skipped (deliberate single-event loss) to avoid a
    // livelock on a deterministically unresolvable reference.
    private static final int MAX_POISON_RESTARTS = 3;

    private final Configuration configuration;
    private final StorageFactory storageFactory;
    private final @Nullable EventLogConverter converter;
    private final @Nullable EventPresentationMapper presentationMapper;
    private final AtomicReference<@Nullable ManagerMetrics> metrics = new AtomicReference<>();
    private final AtomicReference<@Nullable ExportMetrics> exportMetrics = new AtomicReference<>();
    private final AtomicReference<io.micrometer.observation.@Nullable ObservationRegistry> observationRegistry = new AtomicReference<>();
    private final AtomicReference<@Nullable ParserMetrics> parserMetrics = new AtomicReference<>();
    private final AtomicReference<@Nullable ConverterMetrics> converterMetrics = new AtomicReference<>();
    private final DynamicSemaphore exporterSemaphore;
    private final List<WatcherBinding> clstWatchers = new CopyOnWriteArrayList<>();
    // Одно наблюдение за папками на процесс: папки журналов читателей и каталоги кластеров (ADR-0019).
    // Живёт от start() до stop().
    private final AtomicReference<@Nullable FolderWatchHub> folderWatch = new AtomicReference<>();
    private final Map<String, WatcherBinding> taggedWatchers = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> runExporters = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> sessionTokens = new ConcurrentHashMap<>();
    private final Map<String, String> exporterDatabaseNames = new ConcurrentHashMap<>();
    private final Map<String, String> exporterStorageIds = new ConcurrentHashMap<>();
    // Ключ → токен цикла, который его крутит. Карта, а не множество: доживающий после остановки
    // цикл выходит, когда новый цикл того же ключа уже работает, и снимает только свою запись (#117).
    private final Map<String, AtomicBoolean> runningExporterLoops = new ConcurrentHashMap<>();
    private final Set<StorageBinding> activeStorageBindings = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<StorageBinding>> compositeKeyToBindings = new ConcurrentHashMap<>();
    // Keys whose binding conflict was already logged at WARN; suppresses repeated per-minute WARN spam
    // from reviveExporters while the duplicate infobase remains blocked by the active holder.
    private final Set<String> loggedBindingConflicts = ConcurrentHashMap.newKeySet();
    // Ключи, которые оператор остановил явно и которые запрещено поднимать до явного старта.
    // Проверяются в startSingleExporter — единственной точке, через которую проходят и ревайвал, и
    // автостарт, и обработчики состава watcher'а, поэтому подавление не нужно дублировать в каждом
    // из них. Хранятся ровно в той форме, в которой пришли: композитный ключ гасит один экспортёр,
    // голый путь — все экспортёры пути (см. isSuppressed).
    private final Set<String> suppressedKeys = ConcurrentHashMap.newKeySet();
    // Per-path admission monitor. max-concurrent-exporters throttles paths that are actively
    // draining backlog, not live sessions: an exporter holds a semaphore slot only while busy and
    // releases it when it catches up to the tail, so all infobases make progress (see W-12).
    private final Map<String, PathAdmission> pathAdmissions = new ConcurrentHashMap<>();
    // Number of paths currently blocked waiting for a semaphore slot (observability gauge).
    private final AtomicInteger admissionWaiting = new AtomicInteger();

    /** Identifies a single event by the file it was read from and its end position. */
    private record PoisonKey(String fileName, long endPosition) {}
    /** Tracks consecutive reference-resolution timeouts at the same position for one exporter. */
    private record PositionFailure(String fileName, long endPosition, int count) {}
    /**
     * Identifies the exclusive claim of one exporter on a (storage, database) pair.
     *
     * <p>A record rather than a joined string: any separator can legitimately occur inside both
     * components — the database name is a free-form {@code [IBNAME]} template substitution and the
     * storage id is accepted from the client as-is — so {@code ("s", "a:b")} and {@code ("s:a", "b")}
     * used to collapse onto one key and silently refuse to start the second exporter.
     */
    private record StorageBinding(String storageId, String dataBaseName) {}
    // Per-exporter (compositeKey) set of poison positions the converter must skip.
    private final Map<String, Set<PoisonKey>> poisonPositionsByExporter = new ConcurrentHashMap<>();
    // Per-exporter (compositeKey) consecutive-failure counter, keyed by position. Lives here (not in
    // the converter/reader) so it survives session restarts. Mutated only on the exporter's own thread.
    private final Map<String, PositionFailure> timeoutFailuresByExporter = new ConcurrentHashMap<>();
    // Per-exporter (compositeKey) отказ. Пишется ровно там, где растёт счётчик ошибок экспортёров
    // (recordExporterFailure), снимается сессией и stopSingleExporter — но НЕ releaseOwnership:
    // запись обязана пережить выход цикла, иначе экспортёр, чей цикл вышел, исчезал бы с экрана
    // именно тогда, когда сломан сильнее всего (ADR-0004, п. 3). Она же несёт паузу повторной
    // попытки: на выходе цикла пауза нужна ровно так же, как причина.
    private final Map<String, FailureState> exporterFailures = new ConcurrentHashMap<>();

    /**
     * Отказ ключа: серия неуспешных попыток, пауза повторной попытки и — пока экспортёр не
     * заработал — видимая причина.
     *
     * <p>{@code reason == null} значит «серия есть, на экран она сейчас не идёт». У двух половин
     * разное время жизни: видимость снимает сессия, дошедшая до работы (иначе бейдж остался бы
     * красным после починки настройки), серию — только возврат сессии и остановка ключа, как
     * предписывает спека #82, и явный старт оператором (#87). Обе живут в одной записи под одним
     * {@code compute}, чтобы поток экспортёра и остановка под {@code watcherLock} не могли увидеть
     * половину обновления.
     *
     * <p>{@code retryNotBefore} — пауза повторной попытки: раньше этого момента ключ не пробуют
     * снова ни цикл, ни {@code startSingleExporter}. Одно правило на двух потребителей: отказ
     * конструктора хранилища не выводит цикл, и повтор идёт мимо {@code startSingleExporter}.
     *
     * <p>{@code seriesOpen == false} — серию сбросил явный старт оператором
     * ({@link #bringRetryForward}), а причина ещё показывается до исхода его повтора.
     * Следующий отказ начнёт новую серию. Отдельный флаг, а не {@code attempts == 0}: до исхода
     * повтора на экране остаются прежние числа, а {@link ExporterFailure} меньше одной попытки не
     * принимает.
     */
    private record FailureState(String databaseName, @Nullable String reason, Instant since,
                               Instant lastAttempt, int attempts, Instant retryNotBefore,
                               boolean seriesOpen) {

        FailureState {
            // Проверка здесь, а не в ExporterFailure: тот же контракт на дальнем конце означал бы,
            // что null-имя валит не запись отказа, а чтение — getExporterFailures() бросал бы NPE
            // на каждом пересчёте статуса, роняя /api/status и рассылку для всех экспортёров сразу
            // и до снятия записи. Ошибка должна падать там, где её совершили.
            Objects.requireNonNull(databaseName, "databaseName must not be null");
        }

        /**
         * Экспортёр в отказе — его причина сейчас показывается. Единственная граница между отказом и
         * одной только серией неуспешных попыток: по ней и отбирается список отказов, и считается их
         * число, и они обязаны совпадать — по списку рисуется плитка «В отказе», по числу — гейдж и
         * health.
         */
        boolean isFailing() {
            return reason != null;
        }

        /** Публичная форма записи, или {@code null}, если причина сейчас не показывается. */
        @Nullable ExporterFailure toExporterFailure() {
            return isFailing()
                    ? new ExporterFailure(databaseName, reason, since, lastAttempt, attempts)
                    : null;
        }

        /** Пауза повторной попытки ещё идёт. */
        boolean pausesRetryAt(Instant now) {
            return retryNotBefore.isAfter(now);
        }

        /**
         * Запись после очередной неуспешной попытки: продолжает открытую серию или начинает новую —
         * если записи не было или серию сбросил явный старт оператором.
         *
         * @param pauseAfter пауза повторной попытки после n-й неуспешной попытки подряд
         */
        static FailureState afterFailure(@Nullable FailureState previous, String databaseName,
                                         String reason, Instant now, IntFunction<Duration> pauseAfter) {
            if (previous == null || !previous.seriesOpen()) {
                return new FailureState(databaseName, reason, now, now, 1,
                        now.plus(pauseAfter.apply(1)), true);
            }
            int attempts = previous.attempts() + 1;
            return new FailureState(databaseName, reason, previous.since(), now, attempts,
                    now.plus(pauseAfter.apply(attempts)), true);
        }

        /** Экспортёр дошёл до работы: причина уходит с экрана, серия и пауза остаются. */
        FailureState withoutReason() {
            return new FailureState(databaseName, null, since, lastAttempt, attempts, retryNotBefore,
                    seriesOpen);
        }

        /**
         * Явный старт оператором: пауза снята, серия сброшена, причина остаётся до исхода повтора.
         * Записи без видимой причины оставлять незачем — это одна только серия, и её сброс и есть
         * удаление.
         */
        @Nullable FailureState withRetryBroughtForward(Instant now) {
            return isFailing()
                    ? new FailureState(databaseName, reason, since, lastAttempt, attempts, now, false)
                    : null;
        }
    }
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ReentrantLock watcherLock = new ReentrantLock();
    private final ReentrantLock enabledLock = new ReentrantLock();
    private final Condition enabledCondition = enabledLock.newCondition();
    private final AtomicReference<@Nullable ExecutorService> executorService = new AtomicReference<>();
    // Часы записи об отказе: от них считаются начало серии, последняя попытка и пауза повторной
    // попытки, и по ним же её ждут цикл и startSingleExporter. Подменяются только тестами — паузу
    // до max-restart-delay-sec иначе пришлось бы проверять реальным сном.
    private volatile InstantSource clock = InstantSource.system();
    // Package-private seam: only tests stop a loop inside the window before its session starts.
    private volatile Runnable beforeSessionHook = () -> { };
    // Package-private seam: only tests start a new loop right after the old one lets go of its key.
    private volatile Runnable afterOwnershipReleasedHook = () -> { };
    // Package-private seam: only tests replace the folder watch.
    private volatile Supplier<FolderWatchHub> folderWatchFactory = FolderWatchHub::new;

    /**
     * Legacy convenience constructor using the deprecated {@link DefaultStorageFactory} (ClickHouse/
     * Elasticsearch only). Prefer {@link #ExportersManager(Configuration, StorageFactory)} with
     * {@code com.onec.log.starter.DynamicStorageFactory} for full backend support and isolation/spill.
     */
    @SuppressWarnings("removal")
    public ExportersManager(Configuration configuration) {
        this(configuration, new DefaultStorageFactory(configuration), null, null, null);
    }

    public ExportersManager(Configuration configuration, StorageFactory storageFactory) {
        this(configuration, storageFactory, null, null, null);
    }

    public ExportersManager(Configuration configuration, StorageFactory storageFactory,
                            @Nullable EventLogConverter converter) {
        this(configuration, storageFactory, converter, null, null);
    }

    public ExportersManager(Configuration configuration, StorageFactory storageFactory,
                            @Nullable EventLogConverter converter, @Nullable ManagerMetrics metrics) {
        this(configuration, storageFactory, converter, metrics, null);
    }

    /**
     * Creates an exporters manager with all optional dependencies.
     *
     * @param configuration exporter configuration
     * @param storageFactory factory for creating storage backends
     * @param converter optional external event log converter
     * @param metrics optional manager metrics
     * @param presentationMapper optional shared presentation mapper to avoid redundant resource loading
     */
    public ExportersManager(Configuration configuration, StorageFactory storageFactory,
                            @Nullable EventLogConverter converter, @Nullable ManagerMetrics metrics,
                            @Nullable EventPresentationMapper presentationMapper) {
        this.configuration = Objects.requireNonNull(configuration);
        this.storageFactory = Objects.requireNonNull(storageFactory);
        this.converter = converter;
        this.metrics.set(metrics);
        this.presentationMapper = presentationMapper;
        int maxConcurrent = configuration.getMaxConcurrentExporters() > 0
                ? configuration.getMaxConcurrentExporters()
                : DEFAULT_MAX_CONCURRENT_EXPORTERS;
        this.exporterSemaphore = new DynamicSemaphore(maxConcurrent);
    }

    public void setMetrics(@Nullable ManagerMetrics metrics) {
        this.metrics.set(metrics);
    }

    /**
     * Sets export metrics for event-level instrumentation (exported, lost, read counters).
     *
     * <p>Called once during bean creation in auto-configuration before the bean is published.
     *
     * @param exportMetrics export metrics instance, or null to disable
     */
    public void setExportMetrics(@Nullable ExportMetrics exportMetrics) {
        this.exportMetrics.set(exportMetrics);
    }

    /**
     * Sets the Micrometer {@link io.micrometer.observation.ObservationRegistry} for pipeline tracing
     * (task 8.2.1); propagated to each {@link EventLogExporter}. {@code null} disables tracing.
     */
    public void setObservationRegistry(@Nullable io.micrometer.observation.ObservationRegistry registry) {
        this.observationRegistry.set(registry);
    }

    /**
     * Sets parser metrics for LGP/LGF instrumentation.
     *
     * <p>Called once during bean creation in auto-configuration before the bean is published.
     *
     * @param parserMetrics parser metrics instance, or null to disable
     */
    public void setParserMetrics(@Nullable ParserMetrics parserMetrics) {
        this.parserMetrics.set(parserMetrics);
    }

    /**
     * Sets converter metrics for AST→EventLogItem conversion instrumentation.
     *
     * <p>Called once during bean creation in auto-configuration before the bean is published.
     *
     * @param converterMetrics converter metrics instance, or null to disable
     */
    public void setConverterMetrics(@Nullable ConverterMetrics converterMetrics) {
        this.converterMetrics.set(converterMetrics);
    }

    // Package-private: only tests replace the folder watch the manager creates on start().
    void setFolderWatchFactory(Supplier<FolderWatchHub> factory) {
        this.folderWatchFactory = Objects.requireNonNull(factory, "factory must not be null");
    }

    // Package-private: only tests move time.
    void setClock(InstantSource clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Крючок на потоке цикла перед запуском очередной сессии — там, где цикл уже проверил свой
     * токен, но токен сессии ещё не зарегистрировал. Остановка, пришедшая в это окно, иначе
     * наблюдаема только по счастливому совпадению (#117).
     */
    // Package-private: only tests stop a loop inside this window.
    void setBeforeSessionHook(Runnable hook) {
        this.beforeSessionHook = Objects.requireNonNull(hook, "hook must not be null");
    }

    /**
     * Крючок на потоке вышедшего цикла сразу после того, как тот отпустил ключ. Старт того же
     * ключа, пришедший в это мгновение, иначе наблюдаем только по счастливому совпадению (#117).
     */
    // Package-private: only tests start a new loop inside this window.
    void setAfterOwnershipReleasedHook(Runnable hook) {
        this.afterOwnershipReleasedHook = Objects.requireNonNull(hook, "hook must not be null");
    }

    /** Токен цикла, который сейчас владеет ключом; {@code null}, если не владеет никто. */
    // Package-private: tests act as a loop that owns the key, or as one that no longer does.
    @Nullable AtomicBoolean loopTokenOf(String compositeKey) {
        return runExporters.get(compositeKey);
    }

    private void checkSettings() {
        if (configuration.getWritingMaxDop() <= 0)
            throw new ConfigurationException("WritingMaxDegreeOfParallelism cannot be <= 0");
        if (configuration.getCollectedFactor() <= 0)
            throw new ConfigurationException("CollectedFactor cannot be <= 0");
        // Стартер отвергает ноль своим @Min(1), а Configuration из YAML или из кода — только здесь.
        // От нуля удвоение до потолка не дорастает никогда: пауза навсегда нулевая, и отказ
        // повторялся бы без передышки.
        if (configuration.getRestartDelaySec() <= 0)
            throw new ConfigurationException("RestartDelaySec cannot be <= 0");
        if (configuration.getMaxRestartDelaySec() < configuration.getRestartDelaySec())
            throw new ConfigurationException("MaxRestartDelaySec cannot be less than RestartDelaySec");
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }

        // Guard намеренно накрывает ТОЛЬКО валидацию, до создания каких-либо ресурсов.
        // Раньше исключение отсюда оставляло running=true, и повторный start() (а менеджер —
        // SmartLifecycle, контейнер зовёт его сам) молча уходил в no-op по CAS. Расширять guard
        // на всё тело нельзя: сбросив флаг после того, как подняты executor и watcher-потоки,
        // мы дали бы следующему start() создать их второй комплект.
        try {
            checkSettings();
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }

        // До исполнителя: цикл экспортёра, увидевший исполнитель, видит и общее наблюдение, и читатель не заводит
        // своего. Без исключения и на отказе создания: мёртвое наблюдение пишет его само, читатели живут опросом.
        FolderWatchHub watch = folderWatchFactory.get();
        this.folderWatch.set(watch);
        this.executorService.set(Executors.newVirtualThreadPerTaskExecutor());

        if (configuration.getClstFolders().isEmpty()) {
            logger.warn("No cluster folders configured. Manager is running and awaiting folder additions via addClstFolder().");
            return;
        }

        for (ClstFolder clstFolder : configuration.getClstFolders()) {
            File dir = new File(clstFolder.getFolder());
            if (!dir.exists()) {
                logger.warn("Clst folder ({}) doesn't exist. Watcher for this folder will not be started.", clstFolder.getFolder());
                continue;
            }

            try {
                ClstWatcher watcher = newClstWatcher(clstFolder, watch);
                WatcherBinding binding = new WatcherBinding(watcher, List.of());
                wireWatcher(binding);
                clstWatchers.add(binding);
            } catch (Exception e) {
                logger.error("Failed to start watcher for folder: {}", clstFolder.getFolder(), e);
                // closeWatcherSafely здесь не нужен: отказ wiring'а закрывает wireWatcher,
                // а отказ конструктора закрывать нечего.
            }
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        logger.info("Initiating graceful shutdown of {} exporters", runExporters.size());

        // Сначала поднимаем токены циклов, затем — токены активных сессий: runSessionWithErrorHandling
        // проверяет токен цикла внутри sessionTokens.compute и сразу после него, поэтому новая сессия
        // либо не стартует вовсе, либо гарантированно увидит отмену (#107).
        runExporters.values().forEach(cts -> cts.set(true));

        sessionTokens.values().forEach(st -> st.set(true));

        ExecutorService es = this.executorService.get();
        if (es == null) {
            return;
        }
        es.shutdown();
        try {
            if (!es.awaitTermination(configuration.getShutdownGracefulTimeoutSec(), TimeUnit.SECONDS)) {
                logger.warn("Graceful shutdown timeout. Forcing shutdown.");
                es.shutdownNow();

                if (!es.awaitTermination(configuration.getShutdownForceTimeoutSec(), TimeUnit.SECONDS)) {
                    logger.error("Executor did not terminate after force shutdown");
                }
            } else {
                logger.info("All exporters completed gracefully");
            }
        } catch (InterruptedException _) {
            logger.warn("Interrupted during shutdown. Forcing immediate termination.");
            es.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // Под watcherLock: сериализуем с doAddClstFolder, чтобы наблюдатель, добавляемый во время
        // остановки, не попал в уже очищенный список незакрытым (#164).
        watcherLock.lock();
        try {
            for (WatcherBinding binding : clstWatchers) {
                closeWatcherSafely(binding.watcher());
            }
            clstWatchers.clear();
            taggedWatchers.clear();
        } finally {
            watcherLock.unlock();
        }
        // После сессий и наблюдателей кластеров: их подписки к этому времени сняты. Сессия, пережившая
        // принудительную остановку, теряет уведомления и дочитывает опросом. Закрытие ждёт не дольше 5 с.
        FolderWatchHub watch = folderWatch.getAndSet(null);
        if (watch != null) {
            watch.close();
        }
        runExporters.clear();
        sessionTokens.clear();
        exporterDatabaseNames.clear();
        exporterStorageIds.clear();
        runningExporterLoops.clear();
        activeStorageBindings.clear();
        compositeKeyToBindings.clear();
        pathAdmissions.clear();
        // Менеджер остановлен — не отказывает ничто; повторный start() (SmartLifecycle) иначе
        // поднялся бы с причинами от прошлой жизни. Поток сессии, живой после ветки force-shutdown
        // выше, запись сюда не допишет: ключи освобождены, а по ключу пишет только его владелец
        // (ownsKey, #117).
        exporterFailures.clear();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    public int getActiveExportersCount() {
        return runExporters.size();
    }

    @Override
    public int activeExporters() {
        return getActiveExportersCount();
    }

    @Override
    public int admissionWaiting() {
        return getAdmissionWaitingCount();
    }

    @Override
    public int failingExporters() {
        return getFailingExportersCount();
    }

    @Override
    public int failingReadWatchers() {
        return getFailingReadWatchersCount();
    }

    /**
     * Каталоги кластеров, наблюдение за которыми потеряно окончательно: перерегистрация каталога
     * исчерпана, поток наблюдения вышел не по {@code close()} или общее наблюдение за папками мертво —
     * погибло или не создалось на старте ({@link ClstWatcher#isWatcherDead()}, ADR-0019).
     *
     * <p>Экспортёры при этом продолжают работать — перестаёт подхватываться только добавление и
     * удаление информационных баз в {@code 1CV8Clst.lst}. Предназначено для health-детали:
     * менять статус на DOWN по этому признаку нельзя, {@code /actuator/health} опрашивается
     * анонимным Docker HEALTHCHECK, и DOWN перезапускал бы контейнер с работающими экспортёрами.
     *
     * @return пути каталогов с мёртвым watcher'ом; пустой список, если всё в порядке
     */
    public List<String> getDeadWatcherFolders() {
        return clstWatchers.stream()
                .map(WatcherBinding::watcher)
                .filter(ClstWatcher::isWatcherDead)
                .map(ClstWatcher::getFolder)
                .toList();
    }

    /**
     * Каталоги кластеров, у которых последнее чтение или разбор {@code 1CV8Clst.lst} завершились
     * ошибкой (#162). Наблюдатель при этом жив, но держит прежний снимок до первого успешного чтения.
     *
     * @return пути каталогов с неудачным последним чтением; пустой список, если всё в порядке
     */
    public List<String> getFailingReadWatcherFolders() {
        return clstWatchers.stream()
                .map(WatcherBinding::watcher)
                .filter(ClstWatcher::isLastReadFailed)
                .map(ClstWatcher::getFolder)
                .toList();
    }

    /** Число наблюдателей кластеров, у которых последнее чтение {@code 1CV8Clst.lst} завершилось ошибкой (#162). */
    public int getFailingReadWatchersCount() {
        return (int) clstWatchers.stream()
                .map(WatcherBinding::watcher)
                .filter(ClstWatcher::isLastReadFailed)
                .count();
    }

    public int getRunningExportersCount() {
        return runningExporterLoops.size();
    }

    public int getMaxConcurrentExporters() {
        return exporterSemaphore.getMaxPermits();
    }

    /** Number of paths currently blocked waiting for an admission slot (observability). */
    public int getAdmissionWaitingCount() {
        return admissionWaiting.get();
    }

    /** Test hook: a per-path WorkAdmission backed by the real monitor and semaphore. */
    WorkAdmission newWorkAdmissionForTest(String path) {
        return new PerPathWorkAdmission(registerPath(path));
    }

    /** Test hook: currently-available admission slots (over-release would push this above the max). */
    int availableAdmissionSlotsForTest() {
        return exporterSemaphore.availablePermits();
    }

    public Set<String> getActiveExporters() {
        return Set.copyOf(runExporters.keySet());
    }

    /**
     * Re-starts exporters for info bases known to existing watchers but no longer
     * present in {@code runExporters}. Handles the case where an exporter exited
     * its lifecycle loop due to a transient error.
     *
     * <p>Does not create new watchers. Duplicate prevention is handled by
     * {@code putIfAbsent} in {@link #startSingleExporter}.
     *
     * @return number of exporters successfully restarted
     */
    public int reviveExporters() {
        return reviveExporters(Set.of());
    }

    /**
     * Re-starts exporters, skipping watchers associated with the given tags.
     *
     * <p>Tagged watchers are registered via {@link #addClstFolder(ClstFolder, List, String)}.
     * Untagged watchers (e.g. from config-based startup) are always processed.
     *
     * @param excludedTags tags of watchers to skip during revival
     * @return number of exporters successfully restarted
     */
    public int reviveExporters(Set<String> excludedTags) {
        Objects.requireNonNull(excludedTags, "excludedTags must not be null");
        if (!running.get()) {
            return 0;
        }

        watcherLock.lock();
        try {
            Set<WatcherBinding> excludedBindings = excludedTags.stream()
                    .map(taggedWatchers::get)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            int revived = 0;
            for (WatcherBinding binding : clstWatchers) {
                if (excludedBindings.contains(binding)) {
                    continue;
                }

                List<String> storageIds = binding.storageIdsOrNull();
                for (var entry : binding.watcher().getInfoBases().entrySet()) {
                    ClstWatcher.InfoBase infoBase = entry.getValue();
                    revived += startExporter(entry.getKey(), infoBase.name(),
                            infoBase.dataBaseName(), storageIds);
                }
            }
            return revived;
        } finally {
            watcherLock.unlock();
        }
    }

    /**
     * Returns a snapshot of composite-key-to-database-name mappings.
     *
     * @return unmodifiable map of composite key to database name
     */
    public Map<String, String> getExporterDatabaseNames() {
        return Map.copyOf(exporterDatabaseNames);
    }

    /**
     * Returns the composite keys of exporters that have acquired the semaphore and are actively running.
     * Exporters not in this set are waiting for a semaphore permit.
     *
     * @return unmodifiable set of running exporter composite keys
     */
    public Set<String> getRunningExporterKeys() {
        return Set.copyOf(runningExporterLoops.keySet());
    }

    /**
     * Returns a snapshot of composite-key-to-storage-ID mappings.
     *
     * @return unmodifiable map of composite key to storage ID
     */
    public Map<String, String> getExporterStorageIds() {
        return Map.copyOf(exporterStorageIds);
    }

    /**
     * Adds a cluster folder and starts monitoring for info bases.
     *
     * @param clstFolder the cluster folder to add
     * @return number of exporters started for discovered info bases
     * @throws IllegalStateException if the manager is not running
     * @throws ConfigurationException if the folder does not exist
     */
    public int addClstFolder(ClstFolder clstFolder) {
        return addClstFolder(clstFolder, (List<String>) null);
    }

    /**
     * Adds a cluster folder and starts monitoring for info bases, binding to a specific storage.
     *
     * @param clstFolder the cluster folder to add
     * @param storageId  the storage ID to bind exporters to, or null for default
     * @return number of exporters started for discovered info bases
     * @throws IllegalStateException if the manager is not running
     * @throws ConfigurationException if the folder does not exist
     */
    public int addClstFolder(ClstFolder clstFolder, @Nullable String storageId) {
        return addClstFolder(clstFolder, storageId != null ? List.of(storageId) : null);
    }

    /**
     * Adds a cluster folder and starts monitoring for info bases, binding to multiple storages.
     * Each (path, storageId) pair gets its own independent exporter with its own cursor.
     *
     * @param clstFolder the cluster folder to add
     * @param storageIds the storage IDs to bind exporters to, or null for default
     * @return number of exporters started for discovered info bases
     * @throws IllegalStateException if the manager is not running
     * @throws ConfigurationException if the folder does not exist
     */
    public int addClstFolder(ClstFolder clstFolder, @Nullable List<String> storageIds) {
        return doAddClstFolder(clstFolder, storageIds, null);
    }

    /**
     * Adds a cluster folder with a tag for lifecycle tracking.
     *
     * <p>The tag (typically a registration ID) allows targeted removal via
     * {@link #removeClstFolder(String)}. If a watcher with the same tag already exists,
     * it is removed first.
     *
     * @param clstFolder the cluster folder to add
     * @param storageIds the storage IDs to bind exporters to, or null for default
     * @param tag unique identifier for this watcher (e.g. registration ID)
     * @return number of exporters started for discovered info bases
     * @throws IllegalStateException if the manager is not running
     * @throws ConfigurationException if the folder does not exist
     */
    public int addClstFolder(ClstFolder clstFolder, @Nullable List<String> storageIds, String tag) {
        Objects.requireNonNull(tag, "tag must not be null");
        if (!running.get()) {
            throw new IllegalStateException("ExportersManager is not running");
        }
        removeClstFolder(tag);
        return doAddClstFolder(clstFolder, storageIds, tag);
    }

    /**
     * Returns whether a cluster folder watcher with the given tag is currently registered (#97).
     *
     * @param tag registration tag previously passed to {@link #addClstFolder(ClstFolder, List, String)}
     * @return {@code true} if a watcher for this tag is active in the manager
     */
    public boolean hasClstFolder(String tag) {
        Objects.requireNonNull(tag, "tag must not be null");
        return taggedWatchers.containsKey(tag);
    }

    /**
     * Наблюдатель каталога кластера на общем наблюдении за папками. Мёртвое общее наблюдение — не отказ: наблюдатель
     * читает файл кластера, экспортёры баз стартуют, а каталог попадает в {@link #getDeadWatcherFolders()}. Своего
     * {@code WatchService} менеджер наблюдателю не заводит (ADR-0019).
     */
    // Package-private instance method so concurrency tests can synchronize watcher creation with stop() (#164).
    ClstWatcher newClstWatcher(ClstFolder clstFolder, FolderWatchHub watch) throws IOException {
        return new ClstWatcher(clstFolder.getFolder(), clstFolder.getTemplates(), watch);
    }

    private int doAddClstFolder(ClstFolder clstFolder, @Nullable List<String> storageIds,
                                @Nullable String tag) {
        if (!running.get()) {
            throw new IllegalStateException("ExportersManager is not running");
        }

        File dir = new File(clstFolder.getFolder());
        if (!dir.exists()) {
            throw new ConfigurationException("Cluster folder does not exist: " + clstFolder.getFolder());
        }

        int started;
        watcherLock.lock();
        try {
            // Перепроверяем под watcherLock: stop() закрывает и очищает наблюдатели под тем же
            // замком, поэтому добавление, дошедшее сюда после остановки, наблюдателя не создаёт (#164).
            FolderWatchHub watch = folderWatch.get();
            if (!running.get() || watch == null) {
                throw new IllegalStateException("ExportersManager is not running");
            }
            ClstWatcher watcher = newClstWatcher(clstFolder, watch);
            // stop() сбрасывает running до захвата watcherLock; если остановка началась во время
            // создания наблюдателя, закрываем его сразу, не стартуя экспортёры в останавливающийся пул (#164).
            if (!running.get()) {
                closeWatcherSafely(watcher);
                throw new IllegalStateException("ExportersManager is not running");
            }
            WatcherBinding binding = new WatcherBinding(watcher, storageIds);
            started = wireWatcher(binding);
            if (!running.get()) {
                closeWatcherSafely(watcher);
                throw new IllegalStateException("ExportersManager is not running");
            }
            clstWatchers.add(binding);
            if (tag != null) {
                taggedWatchers.put(tag, binding);
            }
        } catch (IllegalStateException | ConfigurationException e) {
            // Не заворачивать IllegalStateException (остановка менеджера) и ConfigurationException.
            throw e;
        } catch (Exception e) {
            // ClstWatcher объявляет checked IOException, поэтому не RuntimeException.
            throw new ConfigurationException("Failed to start watcher for folder: " + clstFolder.getFolder(), e);
        } finally {
            watcherLock.unlock();
        }

        return started;
    }

    /**
     * Стартует экспортёры инфобаз watcher'а и подписывает его на изменения состава.
     *
     * <p>При отказе закрывает {@code watcher}: владение остаётся у вызывающего до
     * возврата из этого метода, и регистрировать закрытый watcher в реестрах нельзя.
     * Поэтому {@code clstWatchers.add} намеренно оставлен в вызывающем коде — иначе
     * отказ после успешной регистрации оставил бы в реестре закрытый объект.
     * Экспортёры, успевшие стартовать до отказа, при этом НЕ останавливаются —
     * поведение обоих исходных блоков сохранено.
     *
     * <p>{@code catch (RuntimeException)} перехватывает и {@link ConfigurationException}:
     * {@code OnecLogException} наследует {@code RuntimeException}. На этом держится
     * вся конструкция — checked-исключений тело метода не бросает.
     *
     * <p>Обработчики состава подписываются лямбдами, захватывающими {@code binding}, а не
     * method reference'ами: иначе они теряют идентичность watcher'а и вынуждены угадывать
     * его storageIds по префиксу пути.
     *
     * @param binding watcher вместе с идентификаторами хранилищ его инфобаз
     * @return количество запущенных экспортёров
     */
    private int wireWatcher(WatcherBinding binding) {
        ClstWatcher watcher = binding.watcher();
        try {
            int started = 0;
            List<String> storageIds = binding.storageIdsOrNull();
            for (var entry : watcher.getInfoBases().entrySet()) {
                ClstWatcher.InfoBase infoBase = entry.getValue();
                started += startExporter(entry.getKey(), infoBase.name(),
                        infoBase.dataBaseName(), storageIds);
            }
            watcher.addInfoBaseAddedListener((path, name, dataBaseName) ->
                    onInfoBaseAdded(path, name, dataBaseName, binding));
            watcher.addInfoBaseDeletedListener((path, name, dataBaseName) ->
                    onInfoBaseDeleted(path, name, binding));
            return started;
        } catch (RuntimeException e) {
            closeWatcherSafely(watcher);
            throw e;
        }
    }

    /**
     * Возвращает ключи экспортёров, которые заводит эта привязка: декартово произведение
     * путей инфобаз watcher'а на его идентификаторы хранилищ.
     *
     * @param binding привязка
     * @return множество композитных ключей
     */
    private Set<String> exporterKeysOf(WatcherBinding binding) {
        return exporterKeysFor(binding.watcher().getInfoBases().keySet(), binding.storageIds());
    }

    /**
     * Строит ключи экспортёров для заданных путей и идентификаторов хранилищ.
     *
     * <p>Пустой набор нормализуется в один экспортёр с {@code storageId = null} — ровно так же,
     * как это делает {@link #startExporter(String, String, String, List)}. Без этой нормализации
     * критерий «покрыто другими» разошёлся бы с реально заведёнными ключами, и два безымянных
     * watcher'а на одной папке перестали бы видеть экспортёры друг друга.
     *
     * @param paths      пути инфобаз
     * @param storageIds идентификаторы хранилищ; пустой набор — конфигурация по умолчанию
     * @return множество композитных ключей
     */
    private Set<String> exporterKeysFor(Collection<String> paths, List<String> storageIds) {
        Set<String> keys = new HashSet<>();
        for (String path : paths) {
            if (storageIds.isEmpty()) {
                keys.add(new ExporterKey(path, null).toKey());
            } else {
                for (String storageId : storageIds) {
                    keys.add(new ExporterKey(path, storageId).toKey());
                }
            }
        }
        return keys;
    }

    /**
     * Возвращает ключи экспортёров, которые обслуживают все привязки, кроме указанной.
     *
     * <p>Сравнение по паре {@code (path, storageId)}, а не по одному пути: две привязки на одну
     * папку с разными хранилищами заводят разные экспортёры, и удаление одной не должно гасить
     * экспортёр другой. Обратное тоже верно — при совпадающих storageId экспортёр физически один
     * и делится между привязками, поэтому гасить его, пока жива вторая, нельзя.
     *
     * @param excluded привязка, которую надо исключить из подсчёта
     * @return множество композитных ключей, покрытых остальными привязками
     */
    private Set<String> keysCoveredByOthers(WatcherBinding excluded) {
        Set<String> covered = new HashSet<>();
        for (WatcherBinding other : clstWatchers) {
            if (other == excluded) {
                continue;
            }
            covered.addAll(exporterKeysOf(other));
        }
        return covered;
    }

    /**
     * Останавливает экспортёры по ключам, не покрытым остальными привязками.
     *
     * @param keys     ключи-кандидаты на остановку
     * @param excluded привязка, от имени которой идёт остановка
     * @return количество фактически остановленных экспортёров
     */
    private int stopKeysNotCoveredByOthers(Set<String> keys, WatcherBinding excluded) {
        Set<String> keysToStop = new HashSet<>(keys);
        keysToStop.removeAll(keysCoveredByOthers(excluded));
        // Не только по runExporters: ключ, чей цикл вышел, в нём отсутствует, но забыть о нём надо
        // — это и есть «уход информационной базы из состава кластера». Счётчик не врёт:
        // stopSingleExporter возвращает на таком ключе false.
        keysToStop.retainAll(knownExporterKeys());

        int stopped = 0;
        for (String key : keysToStop) {
            if (stopSingleExporter(key)) {
                stopped++;
            }
        }
        return stopped;
    }

    /**
     * Ключи, по которым менеджеру ещё есть что забыть: работающие плюс любые с записью об отказе.
     *
     * <p>Именно любые, а не только показанные: у ключа с невидимой серией (сессия дошла до работы и
     * оборвалась отменой изнутри) видимой причины нет, но серия есть, и забыть её обязана та же
     * остановка — иначе она доживёт до {@link #stop()}.
     */
    private Set<String> knownExporterKeys() {
        Set<String> keys = new HashSet<>(runExporters.keySet());
        keys.addAll(exporterFailures.keySet());
        return keys;
    }

    /**
     * Removes a previously tagged cluster folder watcher and stops its unique exporters.
     *
     * <p>Останавливает только те экспортёры, которые не обслуживаются оставшимися привязками.
     * Критерий — пара {@code (path, storageId)}, а не один путь: две привязки на одну папку с
     * разными хранилищами заводят разные экспортёры, и удаление одной не должно гасить экспортёр
     * другой.
     *
     * @param tag the tag used when the watcher was added
     * @return number of exporters stopped
     */
    public int removeClstFolder(String tag) {
        watcherLock.lock();
        try {
            WatcherBinding binding = taggedWatchers.remove(tag);
            if (binding == null) {
                return 0;
            }

            clstWatchers.remove(binding);

            // Закрываем watcher ДО остановки: close() интерраптит и джойнит его поток, а обработчики
            // состава синхронны на этом потоке — после успешного join ни один из них не выполняется
            // и не начнётся, поэтому свип не может разойтись с поздним onInfoBaseAdded. Читать
            // getInfoBases() после close() безопасно: это снапшот из AtomicReference, и обновляется он
            // ДО нотификации обработчиков, то есть финальный снапшот — надмножество всего, что мог
            // поднять поздний обработчик. Прерывание, которое close() может выставить на прерванном
            // join, свипу не мешает: stopSingleExporter ничего не блокирует.
            closeWatcherSafely(binding.watcher());

            int stopped = stopKeysNotCoveredByOthers(exporterKeysOf(binding), binding);

            logger.info("Removed tagged watcher '{}' for folder {}, stopped {} exporters",
                    tag, binding.watcher().getFolder(), stopped);
            return stopped;
        } finally {
            watcherLock.unlock();
        }
    }

    /**
     * Adds a direct exporter for a specific info base path.
     *
     * @param path absolute path to the info base directory
     * @param dataBaseName the database name for the exporter
     * @return true if at least one exporter was started
     * @throws IllegalStateException if the manager is not running
     */
    public boolean addDirectExporter(String path, String dataBaseName) {
        return addDirectExporter(path, dataBaseName, (List<String>) null);
    }

    /**
     * Adds a direct exporter for a specific info base path, binding to a specific storage.
     *
     * @param path absolute path to the info base directory
     * @param dataBaseName the database name for the exporter
     * @param storageId the storage ID to bind the exporter to, or null for default
     * @return true if at least one exporter was started
     * @throws IllegalStateException if the manager is not running
     */
    public boolean addDirectExporter(String path, String dataBaseName, @Nullable String storageId) {
        return addDirectExporter(path, dataBaseName, storageId != null ? List.of(storageId) : null);
    }

    /**
     * Adds a direct exporter for a specific info base path, binding to multiple storages.
     * Each storageId gets its own independent exporter with its own cursor.
     *
     * @param path absolute path to the info base directory
     * @param dataBaseName the database name for the exporter
     * @param storageIds the storage IDs to bind the exporter to, or null for default
     * @return true if at least one exporter was started
     * @throws IllegalStateException if the manager is not running
     */
    public boolean addDirectExporter(String path, String dataBaseName, @Nullable List<String> storageIds) {
        return addDirectExporterWithOutcome(path, dataBaseName, storageIds).started();
    }

    /**
     * Adds a direct exporter for a specific info base path and reports why startup was refused
     * when no exporter was started (#108).
     *
     * @param path         absolute path to the info base directory
     * @param dataBaseName the database name for the exporter
     * @param storageIds   the storage IDs to bind the exporter to, or null for default
     * @return startup count and primary outcome
     * @throws IllegalStateException if the manager is not running
     */
    public DirectStartResult addDirectExporterWithOutcome(String path, String dataBaseName,
                                                          @Nullable List<String> storageIds) {
        if (!running.get()) {
            throw new IllegalStateException("ExportersManager is not running");
        }
        return startExporterWithOutcome(path, dataBaseName, dataBaseName, storageIds);
    }

    /**
     * Stops an exporter by its key.
     *
     * <p>If the key is a composite key (contains separator), stops only that specific exporter.
     * If the key is a plain path (no separator), stops ALL exporters for that path (backward compat).
     *
     * <p><b>Почему под {@code watcherLock}.</b> Останавливаем мы то, что лежит в
     * {@code runExporters}, а кладёт туда {@link #startSingleExporter} — уже после того, как прошёл
     * проверку {@link #isSuppressed(String)}. Без общего замка тик ревайвала успевал бы проскочить
     * проверку до того, как оператор поставит подавление, и положить ключ в {@code runExporters}
     * уже после того, как остановка по нему прошлась: экспортёр оставался бы работать при
     * выставленном подавлении, потому что подавление запрещает старт, а не работу.
     * {@link #reviveExporters(Set)} держит этот же замок на всём цикле, поэтому теперь два сценария
     * строго упорядочены — либо остановка видит поднятый ключ, либо старт видит подавление.
     *
     * <p>Замок не покрывает {@link #addDirectExporter(String, String, List)}: он поднимает экспортёр
     * без watcher'а и вне этого замка. Гонка там — это конкурентные {@code /start} и {@code /stop}
     * по одному ключу от двух операторов, где расходится само намерение, а не состояние; вдобавок
     * {@code /start} снимает подавление явно, то есть это осознанная отмена остановки, а не потеря.
     *
     * <p><b>Изменение контракта с 2.9.</b> Метод отвечает {@code true} и тогда, когда останавливать
     * было нечего, но нашлась запись об отказе — <i>любая</i>, включая уже снятую с экрана серию, а
     * не только показанную оператору причину. Ведущий случай — цикл экспортёра вышел, а карточка
     * осталась, и остановка обязана её погасить; вырожденный — серия без видимой причины, которую
     * оператор в отказе не видел. Оба сводятся к «менеджеру было что забыть», и различать их здесь
     * незачем: ответ и так означает «состояния по этому ключу больше нет».
     *
     * <p>Наблюдаемое следствие — {@code POST /api/exporters/{id}/stop} отдаёт {@code stopped: true}
     * вместо «не найден» там, где раньше отдавал отказ.
     *
     * @param exporterKey the exporter key (composite key or plain path) to stop
     * @return true if at least one exporter was stopped or a failure record was forgotten
     */
    public boolean stopExporterByKey(String exporterKey) {
        watcherLock.lock();
        try {
            // Кандидаты берутся и из отказавших: у ключа, чей цикл вышел, записи в runExporters
            // нет, а карточка на экране есть, и остановка обязана её погасить. stopSingleExporter
            // возвращает на таком ключе false — отсюда отдельный признак «было что забыть».
            if (ExporterKey.isComposite(exporterKey)) {
                boolean hadFailureRecord = exporterFailures.containsKey(exporterKey);
                return stopSingleExporter(exporterKey) || hadFailureRecord;
            }
            List<String> keysToStop = knownExporterKeys().stream()
                    .filter(key -> ExporterKey.covers(exporterKey, key))
                    .toList();
            if (keysToStop.isEmpty()) {
                return false;
            }
            keysToStop.forEach(this::stopSingleExporter);
            return true;
        } finally {
            watcherLock.unlock();
        }
    }

    /**
     * Запрещает поднимать экспортёр по этому ключу, пока подавление не снято.
     *
     * <p>Останавливать сам экспортёр этот метод не обязан — это делает
     * {@link #stopExporterByKey(String)}. Разделение намеренное: остановка нужна и там, где
     * подавление вредно (пересоздание экспортёра при обновлении регистрации), поэтому подавляет
     * только тот, кто действительно хочет, чтобы ключ остался лежать.
     *
     * <p>Форма ключа сохраняется как есть и определяет область действия — см.
     * {@link #stopExporterByKey(String)}: композитный ключ подавляет один экспортёр, голый путь —
     * все экспортёры этого пути, включая те storageId, которые добавят позже. Разворачивать путь в
     * набор композитных ключей нельзя: новый storageId оказался бы неподавленным, а оператор,
     * останавливая путь целиком, хотел ровно обратного.
     *
     * <p><b>Порядок вызовов важен.</b> Тот, кто хочет и остановить, и не пустить обратно, обязан
     * звать {@code suppressExporter} <i>перед</i> {@link #stopExporterByKey(String)}. В обратном
     * порядке между ними успевает отработать тик ревайвала, и экспортёр поднимется обратно ещё до
     * того, как подавление будет выставлено. Пара в правильном порядке отрабатывает атомарно
     * относительно ревайвала — за это отвечает {@code watcherLock} в
     * {@link #stopExporterByKey(String)}.
     *
     * <p>Подавление живёт в памяти. За то, чтобы оно пережило рестарт, отвечает вызывающий
     * (сервер хранит его в регистрации и применяет при автостарте).
     *
     * @param key композитный ключ или путь инфобазы
     */
    public void suppressExporter(String key) {
        Objects.requireNonNull(key, "key must not be null");
        if (suppressedKeys.add(key)) {
            logger.info("Exporter start suppressed for key: {}", key);
        }
    }

    /**
     * Снимает подавление, установленное {@link #suppressExporter(String)}.
     *
     * <p>Голый путь снимает подавление и с самого пути, и со всех его композитных ключей: оператор,
     * запускающий путь целиком, не должен разбираться, какие из его экспортёров гасились по
     * отдельности. Обратная операция несимметрична: композитный ключ снимает только себя и не
     * распечатывает подавленный путь — частичное снятие никто не запрашивал.
     *
     * @param key композитный ключ или путь инфобазы
     * @return {@code true}, если хотя бы одно подавление было снято
     */
    public boolean resumeExporter(String key) {
        Objects.requireNonNull(key, "key must not be null");
        boolean removed = suppressedKeys.removeIf(suppressed -> ExporterKey.covers(key, suppressed));
        if (removed) {
            logger.info("Exporter start suppression lifted for key: {}", key);
        }
        return removed;
    }

    /**
     * Явный старт оператором: снимает паузу повторной попытки и сбрасывает серию неуспешных попыток
     * у экспортёров ключа, чтобы следующая попытка шла сразу, а не через накопленную паузу.
     *
     * <p>Причина при этом остаётся на экране до исхода повтора: он либо снимет её, дойдя до работы,
     * либо заменит свежей. Ложного «работает» между стартом и исходом не бывает. Следующий отказ
     * начнёт новую серию — с базовой паузы.
     *
     * <p>Отдельный метод, а не часть {@link #resumeExporter}: тем снимается и подавление
     * ключей, выброшенных из регистрации при её правке, а это не намерение повторить попытку. И не
     * часть {@link #addDirectExporter(String, String, List)}: его зовёт ревайвал, который паузу
     * обязан соблюдать.
     *
     * <p>Живой цикл, ждущий паузу, просыпается сам — ожидание перечитывает её на каждом шаге, — но
     * не раньше, чем от последней попытки пройдёт {@code restart-delay-sec}. Голый путь — все
     * экспортёры пути, как у подавления.
     *
     * @param key композитный ключ или путь инфобазы
     * @return сколько живых циклов ждали паузу и теперь повторят попытку без неё. Экспортёр, чей
     *         цикл вышел, сюда не входит: его поднимает следующий старт, которому пауза больше не
     *         мешает
     */
    public int bringRetryForward(String key) {
        Objects.requireNonNull(key, "key must not be null");
        Instant now = clock.instant();
        int broughtForward = 0;
        for (String compositeKey : exporterFailures.keySet()) {
            if (!ExporterKey.covers(key, compositeKey)) {
                continue;
            }
            AtomicBoolean wasPaused = new AtomicBoolean();
            exporterFailures.computeIfPresent(compositeKey, (_, state) -> {
                wasPaused.set(state.pausesRetryAt(now));
                return state.withRetryBroughtForward(now);
            });
            if (wasPaused.get() && runExporters.containsKey(compositeKey)) {
                broughtForward++;
            }
        }
        if (broughtForward > 0) {
            logger.info("Pending retry brought forward by an operator for {} exporter(s) of key: {}",
                    broughtForward, key);
        }
        return broughtForward;
    }

    /**
     * Снимает паузу повторной попытки и сбрасывает серию у всех отказавших экспортёров, привязанных
     * к указанному хранилищу (а также у некомпозитных ключей без собственного {@code storageId},
     * использующих глобально активное хранилище) (#106).
     *
     * <p>Работающие экспортёры с незакрытой серией ({@code reason == null}) не затрагиваются: паузы
     * у них нет. Причина отказа у затронутых остаётся на экране до исхода следующей попытки.
     *
     * @param storageId идентификатор сохранённого хранилища
     * @return количество отказавших экспортёров, для которых пауза и серия были сброшены
     */
    public int bringRetryForwardForStorage(String storageId) {
        Objects.requireNonNull(storageId, "storageId must not be null");
        Instant now = clock.instant();
        int lifted = 0;
        for (String compositeKey : exporterFailures.keySet()) {
            String keyStorageId = ExporterKey.storageId(compositeKey);
            if (keyStorageId != null && !storageId.equals(keyStorageId)) {
                continue;
            }
            if (bringFailingRetryForward(compositeKey, now)) {
                lifted++;
            }
        }
        if (lifted > 0) {
            logger.info("Retry pause lifted after storage '{}' update for {} failing exporter(s)",
                    storageId, lifted);
        }
        return lifted;
    }

    /**
     * Снимает паузу и сбрасывает серию у всех отказавших экспортёров (при сохранении конфигурации,
     * #106). Работающие сессии с незакрытой серией не трогает.
     */
    private int bringFailingRetriesForward() {
        Instant now = clock.instant();
        int lifted = 0;
        for (String compositeKey : exporterFailures.keySet()) {
            if (bringFailingRetryForward(compositeKey, now)) {
                lifted++;
            }
        }
        return lifted;
    }

    private boolean bringFailingRetryForward(String compositeKey, Instant now) {
        AtomicBoolean lifted = new AtomicBoolean();
        exporterFailures.computeIfPresent(compositeKey, (_, state) -> {
            if (!state.isFailing()) {
                return state;
            }
            lifted.set(true);
            return state.withRetryBroughtForward(now);
        });
        return lifted.get();
    }

    /**
     * Возвращает снимок подавленных ключей в том виде, в котором они были заданы.
     *
     * @return неизменяемое множество ключей
     */
    public Set<String> getSuppressedKeys() {
        return Set.copyOf(suppressedKeys);
    }

    /**
     * Проверяет, запрещён ли старт экспортёра с этим композитным ключом.
     *
     * <p>Матчинг двухуровневый — по самому ключу и по его пути. Проверять только композитную форму
     * недостаточно: {@link #stopExporterByKey(String)} принимает и голый путь, и в этом случае
     * подавление хранится путём, а {@code startSingleExporter} строит ключ всегда композитным.
     *
     * @param compositeKey ключ вида {@code path} или {@code path|storageId}
     * @return {@code true}, если старт подавлен
     */
    boolean isSuppressed(String compositeKey) {
        if (suppressedKeys.isEmpty()) {
            return false;
        }
        return suppressedKeys.contains(compositeKey)
                || suppressedKeys.contains(ExporterKey.path(compositeKey));
    }

    /**
     * Снимает подавление и поднимает экспортёры ровно по этому ключу, ничего вокруг не трогая.
     *
     * <p>Это явный старт оператором, поэтому снимается и пауза повторной попытки
     * ({@link #bringRetryForward}): иначе экспортёр, чей цикл вышел, не поднялся бы до её конца.
     *
     * <p>Существует потому, что «перезапустить регистрацию» и «запустить один остановленный
     * экспортёр» — разные операции. Путь через {@link #addClstFolder(ClstFolder, List, String)}
     * первым делом делает {@link #removeClstFolder(String)}, то есть сносит watcher целиком: все
     * соседние инфобазы той же папки получили бы остановку экспортёров, закрытие writer'ов и
     * повторное чтение от курсора. Здесь же поднимается только пара {@code (path, storageId)}.
     *
     * <p>Обслуживает только инфобазы, известные существующим watcher'ам. Для прямых экспортёров
     * watcher'а нет — их поднимает {@link #addDirectExporter(String, String, List)} после
     * {@link #resumeExporter(String)}; здесь их искать негде и незачем.
     *
     * @param key композитный ключ или путь инфобазы
     * @return количество поднятых экспортёров
     */
    public int startExporterByKey(String key) {
        Objects.requireNonNull(key, "key must not be null");
        resumeExporter(key);
        bringRetryForward(key);
        if (!running.get()) {
            return 0;
        }

        watcherLock.lock();
        try {
            int started = 0;
            for (WatcherBinding binding : clstWatchers) {
                started += startKeyFromBinding(key, binding);
            }
            return started;
        } finally {
            watcherLock.unlock();
        }
    }

    /** Поднимает экспортёры этого ключа в рамках одной привязки; 0, если она его не обслуживает. */
    private int startKeyFromBinding(String key, WatcherBinding binding) {
        String path = ExporterKey.path(key);
        ClstWatcher.InfoBase infoBase = binding.watcher().getInfoBases().get(path);
        if (infoBase == null) {
            return 0;
        }

        List<String> storageIds = binding.storageIdsOrNull();
        if (ExporterKey.isComposite(key)) {
            String storageId = ExporterKey.storageId(key);
            if (storageIds == null || !storageIds.contains(storageId)) {
                return 0;
            }
            storageIds = List.of(storageId);
        }
        return startExporter(path, infoBase.name(), infoBase.dataBaseName(), storageIds);
    }

    private boolean stopSingleExporter(String compositeKey) {
        AtomicBoolean cts = runExporters.remove(compositeKey);
        String databaseName = exporterDatabaseNames.remove(compositeKey);
        // null for a non-composite key: the map is filled only when storageId != null, and
        // ExporterKey(path, null).storageQualifier() is exactly what the session computed.
        String storageId = exporterStorageIds.remove(compositeKey);
        // Счёт таймаутов — раньше отравленных позиций: цикл помечает позицию изнутри compute по
        // счёту (handleReferenceTimeout), и снятие счёта дожидается этой пометки, чтобы следующая
        // строка сняла и её.
        timeoutFailuresByExporter.remove(compositeKey);
        poisonPositionsByExporter.remove(compositeKey);
        // Здесь, а не в releaseOwnership: остановка ключа — намерение оператора, выход цикла — нет
        // (ADR-0004, п. 3). Поток экспортёра ещё жив, но по ключу больше не пишет: ключ снят выше,
        // а владение проверяется внутри той же операции, что и запись (ownsKey, #117).
        forgetExporterFailure(compositeKey);
        releaseBindings(compositeKey);
        if (cts == null) {
            return false;
        }
        AtomicBoolean st = sessionTokens.remove(compositeKey);
        if (st != null) {
            st.set(true);
        }
        cts.set(true);
        unregisterExporterMetrics(databaseName, storageQualifierOf(compositeKey, storageId));
        logger.info("Exporter stopped by key: {}", compositeKey);
        recordExporterStopped();
        return true;
    }

    /**
     * The qualifier the exporter's session created its storage with — the spill gauges are keyed
     * by it, so decommissioning must reproduce it rather than match on the database name alone
     * (that would take down the sibling serving the same database into another storage).
     */
    private static String storageQualifierOf(String compositeKey, @Nullable String storageId) {
        return new ExporterKey(ExporterKey.path(compositeKey), storageId).storageQualifier();
    }

    private void unregisterExporterMetrics(@Nullable String databaseName, String storageQualifier) {
        if (databaseName == null) {
            return;
        }
        ExportMetrics exportMetricsValue = exportMetrics.get();
        if (exportMetricsValue != null) {
            exportMetricsValue.unregisterExporter(databaseName, storageQualifier);
        }
    }

    /**
     * Возвращает привязку по тегу.
     *
     * @apiNote Только для тестов: даёт им вызвать обработчики состава напрямую с реальной привязкой.
     * Срабатывание обработчиков от изменения {@code 1CV8Clst.lst} покрыто в {@code ClstWatcherTest},
     * поэтому здесь незачем гонять WatchService ради проверки логики остановки.
     */
    @Nullable WatcherBinding taggedBindingForTest(String tag) {
        return taggedWatchers.get(tag);
    }

    /**
     * Проверяет, что привязка всё ещё обслуживается менеджером.
     *
     * <p>Событие состава может прийти уже после {@link #removeClstFolder(String)}: закрытие watcher'а
     * джойнит его поток с таймаутом, и если таймаут вышел, поток жив и продолжает нотифицировать.
     * Такое событие протухшее — привязки в {@link #clstWatchers} больше нет, и поднятый по нему
     * экспортёр никто не остановит до {@code stop()}.
     *
     * <p>Сравнение вырождается в идентичность: {@code equals} записи покомпонентный, а
     * {@link ClstWatcher} собственного {@code equals} не имеет — на этом же держится
     * {@code clstWatchers.remove(binding)} в {@link #removeClstFolder(String)}.
     */
    private boolean isActive(WatcherBinding binding) {
        return clstWatchers.contains(binding);
    }

    void onInfoBaseAdded(String path, String name, String dataBaseName, WatcherBinding binding) {
        if (!isActive(binding)) {
            logger.debug("Ignoring info base added event for {}: watcher binding is no longer active", path);
            return;
        }

        startExporter(path, name, dataBaseName, binding.storageIdsOrNull());

        // Привязку могли снять, пока мы стартовали: проверка выше и удаление из clstWatchers не
        // атомарны. Тогда свип в removeClstFolder этот экспортёр уже не увидел — снимаем сами.
        if (!isActive(binding)) {
            int stopped = stopKeysNotCoveredByOthers(
                    exporterKeysFor(List.of(path), binding.storageIds()), binding);
            if (stopped > 0) {
                logger.info("Stopped {} exporter(s) for \"{}\": watcher binding was removed during start",
                        stopped, name);
            }
        }
    }

    /**
     * Останавливает экспортёры исчезнувшей инфобазы — но только те, которые не обслуживаются
     * другими привязками.
     *
     * <p>Критерий тот же, что в {@link #removeClstFolder(String)}: пара {@code (path, storageId)}.
     * «Останавливать свои ключи» здесь недостаточно — две привязки на одну папку с одинаковым
     * storageId дают один и тот же ключ, и он «свой» для обеих; погасив его по исчезновению
     * инфобазы у одной, мы оборвём экспорт, который вторая по-прежнему обслуживает.
     *
     * <p>Протухшее событие (см. {@link #isActive}) игнорируем: ключи снятой привязки уже подметены
     * в {@link #removeClstFolder(String)}, а всё, что осталось работать на этой паре, заведено
     * кем-то другим — например {@link #addDirectExporter(String, String, String)}.
     */
    void onInfoBaseDeleted(String path, String name, WatcherBinding binding) {
        if (!isActive(binding)) {
            logger.debug("Ignoring info base deleted event for {}: watcher binding is no longer active", path);
            return;
        }

        int stopped = stopKeysNotCoveredByOthers(
                exporterKeysFor(List.of(path), binding.storageIds()), binding);
        if (stopped > 0) {
            logger.info("Event log exporter for \"{}\" is stopped", name);
        }
    }

    int startExporter(String path, String name, String dataBaseName) {
        return startExporter(path, name, dataBaseName, (List<String>) null);
    }

    int startExporter(String path, String name, String dataBaseName, @Nullable String storageId) {
        return startExporter(path, name, dataBaseName, storageId != null ? List.of(storageId) : null);
    }

    int startExporter(String path, String name, String dataBaseName, @Nullable List<String> storageIds) {
        return startExporterWithOutcome(path, name, dataBaseName, storageIds).startedCount();
    }

    private DirectStartResult startExporterWithOutcome(String path, String name, String dataBaseName,
                                                       @Nullable List<String> storageIds) {
        File logFolder = Paths.get(path, "1Cv8Log").toFile();
        File lgfFile = new File(logFolder, "1Cv8.lgf");

        if (!lgfFile.exists()) {
            logger.info("Event log of \"{}\" is in \"new\" format, it won't be handled", name);
            return new DirectStartResult(0, DirectStartResult.Outcome.LOG_NOT_FOUND);
        }

        if (!running.get()) {
            return new DirectStartResult(0, DirectStartResult.Outcome.EXECUTOR_UNAVAILABLE);
        }

        if (storageIds == null || storageIds.isEmpty()) {
            DirectStartResult.Outcome outcome = startSingleExporter(path, name, dataBaseName, null, logFolder);
            return new DirectStartResult(outcome == DirectStartResult.Outcome.STARTED ? 1 : 0, outcome);
        }

        int started = 0;
        DirectStartResult.Outcome firstRefusal = null;
        for (String storageId : storageIds) {
            DirectStartResult.Outcome outcome =
                    startSingleExporter(path, name, dataBaseName, storageId, logFolder);
            if (outcome == DirectStartResult.Outcome.STARTED) {
                started++;
            } else if (firstRefusal == null) {
                firstRefusal = outcome;
            }
        }
        DirectStartResult.Outcome primary = started > 0
                ? DirectStartResult.Outcome.STARTED
                : Objects.requireNonNullElse(firstRefusal, DirectStartResult.Outcome.EXECUTOR_UNAVAILABLE);
        return new DirectStartResult(started, primary);
    }

    private DirectStartResult.Outcome startSingleExporter(String path, String name, String dataBaseName,
                                                          @Nullable String storageId, File logFolder) {
        String compositeKey = new ExporterKey(path, storageId).toKey();

        // Подавление проверяется здесь, потому что это единственная точка, через которую проходят
        // все пути подъёма: ревайвал, автостарт, обработчики состава watcher'а и прямое добавление.
        // Проверка в каждом из них по отдельности разъехалась бы при добавлении следующего.
        if (isSuppressed(compositeKey)) {
            logger.debug("Not starting exporter {}: explicitly stopped by an operator", compositeKey);
            return DirectStartResult.Outcome.SUPPRESSED;
        }

        // Идемпотентность проверяем ДО acquireBinding. Иначе ревайв (ExporterRevivalScheduler зовёт
        // reviveExporters раз в минуту и безусловно прогоняет startExporter по всем инфобазам,
        // включая уже работающие) упирается в занятую самим же экспортёром привязку
        // (storageId, dataBaseName) и пишет WARN о конфликте на каждый живой экспортёр. Результат
        // тот же, что дал бы putIfAbsent ниже, — false и нетронутое состояние; настоящие конфликты
        // (другой compositeKey на ту же пару storage+БД) по-прежнему предупреждаются.
        if (runExporters.containsKey(compositeKey)) {
            return DirectStartResult.Outcome.ALREADY_RUNNING;
        }

        // Пауза повторной попытки — рядом с подавлением и по тому же доводу: все пути подъёма
        // проходят здесь. Здесь её ждёт только экспортёр, чей цикл вышел, — живой цикл ждёт её сам
        // (sleepBeforeRetry). Явный старт оператором снимает её раньше (bringRetryForward).
        FailureState failure = exporterFailures.get(compositeKey);
        if (failure != null && failure.pausesRetryAt(clock.instant())) {
            logger.debug("Not starting exporter {}: retry pause until {}", compositeKey,
                    failure.retryNotBefore());
            return DirectStartResult.Outcome.RETRY_PAUSED;
        }

        StorageBinding binding = storageId == null ? null : new StorageBinding(storageId, dataBaseName);
        if (!acquireBinding(compositeKey, binding)) {
            return DirectStartResult.Outcome.BINDING_CONFLICT;
        }

        AtomicBoolean cancellationToken = new AtomicBoolean(false);
        AtomicBoolean existing = runExporters.putIfAbsent(compositeKey, cancellationToken);
        if (existing != null) {
            releaseBinding(binding);
            return DirectStartResult.Outcome.ALREADY_RUNNING;
        }

        try {
            ExecutorService es = this.executorService.get();
            if (es == null) {
                runExporters.remove(compositeKey, cancellationToken);
                releaseBinding(binding);
                logger.warn("Cannot start exporter for {}: executor not initialized", compositeKey);
                return DirectStartResult.Outcome.EXECUTOR_UNAVAILABLE;
            }
            exporterDatabaseNames.put(compositeKey, dataBaseName);
            if (storageId != null) {
                exporterStorageIds.put(compositeKey, storageId);
            }
            if (binding != null) {
                compositeKeyToBindings.put(compositeKey, Set.of(binding));
            }
            // Future намеренно не сохраняется — ждать завершения экспортёра здесь некому, — но и
            // молча его терять нельзя: без catch любой отказ на бутстрапе (registerPath, MDC,
            // создание сессии) исчезает внутри Future, и экспортёр просто «не работает» без следа
            // в логе. Ошибки самой сессии сюда не доходят, их разбирает runSessionWithErrorHandling,
            // а обрыв цикла — executeExporterLifecycle, пока ключ ещё его.
            es.submit(() -> {
                try {
                    runExporterLoop(compositeKey, dataBaseName, logFolder, cancellationToken, storageId);
                } catch (Exception | Error e) { // NOSONAR java:S1181 - Error из Future не прочтёт никто (#134)
                    recordExporterFailure(compositeKey, cancellationToken, dataBaseName, e, FailurePoint.TASK);
                }
            });
            logger.info("Event log exporter for \"{}\" to \"{}\" is started (storageId: {})", name, dataBaseName, storageId);
            recordExporterStarted();
            return DirectStartResult.Outcome.STARTED;
        } catch (Exception e) {
            // Откат — той же операцией, что уборка вышедшего цикла: снятое по ключу после того, как
            // ключ отпущен, досталось бы циклу, поднятому в это мгновение (#117). Привязка к этому
            // моменту записана в compositeKeyToBindings и снимается вместе с ключом.
            releaseOwnership(compositeKey, cancellationToken);
            if (e instanceof RejectedExecutionException) {
                logger.warn("Cannot start exporter for {}: executor is shut down", compositeKey);
                return DirectStartResult.Outcome.EXECUTOR_UNAVAILABLE;
            }
            throw e;
        }
    }

    /**
     * Attempts to acquire a storage binding for conflict detection.
     *
     * @param binding the claim to acquire, or {@code null} when no storage is bound and no claim is needed
     * @return {@code true} when the caller may proceed, {@code false} when another exporter holds the claim
     */
    private boolean acquireBinding(String compositeKey, @Nullable StorageBinding binding) {
        if (binding == null) {
            return true;
        }
        if (activeStorageBindings.add(binding)) {
            loggedBindingConflicts.remove(compositeKey);
            return true;
        }
        if (loggedBindingConflicts.add(compositeKey)) {
            logger.warn("Conflict: database '{}' is already being exported to storage '{}'",
                    binding.dataBaseName(), binding.storageId());
        } else {
            logger.debug("Conflict persists: database '{}' is already being exported to storage '{}' (key: {})",
                    binding.dataBaseName(), binding.storageId(), compositeKey);
        }
        return false;
    }

    private void releaseBinding(@Nullable StorageBinding binding) {
        if (binding != null) {
            activeStorageBindings.remove(binding);
        }
    }

    private void releaseBindings(String compositeKey) {
        loggedBindingConflicts.remove(compositeKey);
        Set<StorageBinding> bindings = compositeKeyToBindings.remove(compositeKey);
        if (bindings != null) {
            activeStorageBindings.removeAll(bindings);
        }
    }

    /** Registers an exporter's interest in a path, creating the shared monitor on first use. */
    private PathAdmission registerPath(String path) {
        return pathAdmissions.compute(path, (_, existing) -> {
            PathAdmission admission = existing != null ? existing : new PathAdmission(path);
            admission.refCount++;
            return admission;
        });
    }

    /** Drops an exporter's interest in a path, removing the monitor when the last one leaves. */
    private void deregisterPath(String path) {
        pathAdmissions.compute(path, (_, admission) -> {
            if (admission == null) {
                return null;
            }
            if (--admission.refCount <= 0) {
                admission.releaseLeakedPermit();
                return null;
            }
            return admission;
        });
    }

    /**
     * Blocks until a semaphore slot is available or cancellation is requested. Fair semaphore →
     * waiters are served in order. Counts the wait in the observability gauge.
     */
    private boolean awaitSemaphorePermit(CancellationToken token, String path) throws InterruptedException {
        // tryAcquire(0, ...) honors the fair queue (unlike the no-arg tryAcquire, which barges).
        if (exporterSemaphore.tryAcquire(0, TimeUnit.MILLISECONDS)) {
            return true; // slot available immediately — no throttling, no log
        }
        int waiting = admissionWaiting.incrementAndGet();
        logger.info("Exporter path {} throttled: waiting for a work-admission slot ({} path(s) waiting, limit {})",
                path, waiting, exporterSemaphore.getMaxPermits());
        try {
            while (!token.isCancellationRequested()) {
                if (exporterSemaphore.tryAcquire(SEMAPHORE_ACQUIRE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    logger.info("Exporter path {} admitted", path);
                    return true;
                }
            }
        } finally {
            admissionWaiting.decrementAndGet();
        }
        return false;
    }

    /**
     * Per-path admission monitor shared by all co-located exporters (same .lgp path, different
     * storageId). The path holds exactly one semaphore slot while at least one of its exporters is
     * actively draining backlog ({@code busyHolders > 0}); the slot is released when the last one
     * goes idle. Invariants: (P1) held slots == paths with busyHolders>0; (P2) a co-located exporter
     * does not proceed until the path's slot is actually held; (P3) release() runs exactly once on
     * the 1→0 transition; (P4/P5) covered by the caller's finally + fair semaphore.
     */
    private final class PathAdmission {
        private final String path;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition acquireDone = lock.newCondition();
        private int busyHolders;      // exporters currently admitted (busy) on this path
        private boolean permitHeld;   // one semaphore slot currently held for this path
        private boolean acquiring;    // an exporter is currently blocking to acquire the slot
        private int refCount;         // lifecycle: alive exporters referencing this path (guarded by pathAdmissions.compute)

        PathAdmission(String path) {
            this.path = path;
        }

        /** Idle→busy transition: ensure this path holds a slot. Returns false if cancelled while waiting. */
        boolean acquireSlot(CancellationToken token) throws InterruptedException {
            lock.lock();
            try {
                while (true) {
                    if (permitHeld) {
                        busyHolders++;      // piggyback on the already-held slot
                        return true;
                    }
                    if (acquiring) {
                        if (token.isCancellationRequested()) {
                            return false;
                        }
                        acquireDone.await(); // another exporter is acquiring; wait for it
                        continue;
                    }
                    acquiring = true;       // become the acquirer
                    break;
                }
            } finally {
                lock.unlock();
            }

            // Block on the semaphore OUTSIDE the monitor lock so concurrent releases are not blocked.
            boolean got = false;
            try {
                got = awaitSemaphorePermit(token, path);
            } finally {
                lock.lock();
                try {
                    acquiring = false;
                    if (got) {
                        permitHeld = true;
                        busyHolders++;
                    }
                    acquireDone.signalAll();
                } finally {
                    lock.unlock();
                }
            }
            return got;
        }

        /** Busy→idle transition: release the shared slot when the last busy holder leaves. */
        void releaseSlot() {
            lock.lock();
            try {
                if (busyHolders > 0) {
                    busyHolders--;
                    if (busyHolders == 0 && permitHeld) {
                        exporterSemaphore.release();
                        permitHeld = false;
                    }
                }
            } finally {
                lock.unlock();
            }
        }

        /** Defensive: release a still-held slot when the monitor is dropped (should not normally happen). */
        void releaseLeakedPermit() {
            lock.lock();
            try {
                if (permitHeld) {
                    logger.warn("Path {} dropped while still holding an admission slot (busyHolders={}); releasing",
                            path, busyHolders);
                    exporterSemaphore.release();
                    permitHeld = false;
                    busyHolders = 0;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Per-session {@link WorkAdmission} bound to a path's {@link PathAdmission}. Its {@code held}
     * flag is confined to the exporter's read thread, making acquire/release idempotent and keeping
     * the path's busyHolders correctly matched even if the exporter double-releases.
     */
    private static final class PerPathWorkAdmission implements WorkAdmission {
        private final PathAdmission path;
        private boolean held;

        PerPathWorkAdmission(PathAdmission path) {
            this.path = path;
        }

        @Override
        public boolean acquire(CancellationToken token) throws InterruptedException {
            if (held) {
                return true;
            }
            boolean got = path.acquireSlot(token);
            if (got) {
                held = true;
            }
            return got;
        }

        @Override
        public void release() {
            if (!held) {
                return;
            }
            held = false;
            path.releaseSlot();
        }
    }

    private void runExporterLoop(String compositeKey, String dataBaseName, File logFolder,
                                 AtomicBoolean shutdownToken, @Nullable String storageId) {
        String path = ExporterKey.path(compositeKey);
        // Every exporter starts and registers its path — no upfront blocking on a slot. A semaphore
        // slot is taken lazily by the session only while it is actively draining backlog, so paths
        // beyond max-concurrent-exporters make progress instead of starving.
        PathAdmission pathAdmission = registerPath(path);

        // Не put: задача остановленного цикла может начаться позже задачи нового того же ключа и
        // затёрла бы его запись. Тестом не закреплено: порядок старта задач без шва не задать.
        runningExporterLoops.compute(compositeKey,
                (_, current) -> ownsKey(compositeKey, shutdownToken) ? shutdownToken : current);

        String exporterId = UUID.randomUUID().toString().substring(0, 8);
        // The qualifier, not dataBaseName, is what tells this exporter apart from a namesake
        // serving the same information base into another storage — and it is what
        // unregisterExporterMetrics passes back when the exporter is decommissioned. Carried on
        // the context so ExportMetrics keys its per-exporter meters by it (issue #62). Computed
        // once here rather than per session: it is derived from (path, storageId), both fixed for
        // the lifetime of this loop, and runSessionWithErrorHandling derives the same value.
        ExportContext baseContext = new ExportContext(
                exporterId, dataBaseName, null, StorageType.PENDING,
                storageQualifierOf(compositeKey, storageId));

        MdcContextManager.runWithContext(baseContext, () ->
                executeExporterLifecycle(compositeKey, dataBaseName, logFolder, shutdownToken, storageId,
                        baseContext, pathAdmission));
    }

    private void executeExporterLifecycle(String compositeKey, String dataBaseName, File logFolder,
                                          AtomicBoolean shutdownToken, @Nullable String storageId,
                                          ExportContext baseContext, PathAdmission pathAdmission) {
        String path = ExporterKey.path(compositeKey);
        try {
            while (!shutdownToken.get() && !Thread.currentThread().isInterrupted()
                    && waitUntilEnabled(shutdownToken)) {

                boolean sessionCancelled = runSessionWithErrorHandling(
                        compositeKey, dataBaseName, logFolder, shutdownToken, baseContext, storageId, pathAdmission);

                if (sessionCancelled && !shutdownToken.get()) {
                    logger.info("Restarting exporter session for {} with updated configuration", dataBaseName);
                } else if (!shutdownToken.get() && !Thread.currentThread().isInterrupted()) {
                    sleepBeforeRetry(compositeKey, shutdownToken);
                }
            }
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - см. комментарий
            // Здесь, а не в задаче: после releaseOwnership ключ уже не наш, и отказ оборвавшегося
            // цикла не записался бы — запись обязана пережить выход цикла (ADR-0004, п. 3). Error —
            // тоже: иначе цикл выходил молча, и экспортёр поднимал только ревайвал, без паузы и без
            // причины на экране (#134, ADR-0013).
            recordExporterFailure(compositeKey, shutdownToken, dataBaseName, e, FailurePoint.TASK);
        } finally {
            runningExporterLoops.remove(compositeKey, shutdownToken);
            deregisterPath(path);
            releaseOwnership(compositeKey, shutdownToken);
        }
    }

    private boolean runSessionWithErrorHandling(String compositeKey, String dataBaseName, File logFolder,
                                                AtomicBoolean shutdownToken, ExportContext baseContext,
                                                @Nullable String storageId, PathAdmission pathAdmission) {
        beforeSessionHook.run();
        var sessionToken = new AtomicBoolean(false);
        // Токен сессии регистрирует только владелец ключа, и внутри той же операции над картой, что
        // и отмена в stopSingleExporter: иначе остановка между проверкой токена цикла и этой
        // строкой запускала сессию, которую некому отменить, а доживающий цикл затирал бы токен
        // сессии нового (#117).
        AtomicBoolean registered = sessionTokens.compute(compositeKey,
                (_, current) -> ownsKey(compositeKey, shutdownToken) && !shutdownToken.get() ? sessionToken : current);
        if (registered != sessionToken) {
            shutdownToken.set(true);
            return true;
        }
        if (shutdownToken.get()) {
            sessionToken.set(true);
            sessionTokens.remove(compositeKey, sessionToken);
            return true;
        }
        boolean sessionCancelled;
        try {
            String path = ExporterKey.path(compositeKey);
            String storageQualifier = new ExporterKey(path, storageId).storageQualifier();
            PoisonPositions sessionPoison = (fileName, endPosition) -> isPoison(compositeKey, fileName, endPosition);
            executeExporterSession(compositeKey, dataBaseName, logFolder, sessionToken, shutdownToken,
                    baseContext, storageId, storageQualifier, sessionPoison, pathAdmission);
            // Сессия вернула управление без исключения — здесь снимается и серия, а не только
            // видимая запись.
            forgetFailureAfterSession(compositeKey, shutdownToken);
        } catch (CancellationException _) {
            shutdownToken.set(true);
        } catch (ConfigurationException e) {
            shutdownToken.set(true);
            recordExporterFailure(compositeKey, shutdownToken, dataBaseName, e, FailurePoint.CONFIGURATION);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("EventLogExporter interrupted", e);
        } catch (Exception ex) {
            // Both handled conditions arrive WRAPPED: EventLogExporter.start() runs the session inside
            // MdcContextManager.runWithContext and rethrows anything that is not already an
            // EventLogExporterException as `new EventLogExporterException("Unexpected error…", cause)`.
            // A direct `catch (ConversionInterruptedException)` therefore never fires — the cause chain
            // must be unwrapped, exactly as it already is for the timeout twin.
            ConversionInterruptedException interrupted =
                    ExceptionUtils.findCause(ex, ConversionInterruptedException.class);
            ReferenceResolutionTimeoutException timeout =
                    ExceptionUtils.findCause(ex, ReferenceResolutionTimeoutException.class);
            if (interrupted != null) {
                // The unchecked twin of the InterruptedException branch above: an interrupt raised
                // inside reference resolution surfaces as this type. It means "we were told to stop",
                // not "the exporter failed", so it must not reach recordExporterFailure() — otherwise
                // every forced shutdown (es.shutdownNow()) would log an ERROR and bump the failure
                // counter the revival scheduler reacts to.
                Thread.currentThread().interrupt();
                logger.warn("EventLogExporter interrupted during conversion for database: {}", dataBaseName);
            } else if (timeout != null) {
                // A reference-resolution timeout is a handled, recovering condition (it drives a
                // session restart and, past MAX_POISON_RESTARTS, a poison-skip). It is already
                // observable via onec.log.converter.reference.timeout and .poison.skipped, so it is
                // NOT counted as a hard exporter error — that counter is for real/unexpected failures.
                handleReferenceTimeout(compositeKey, shutdownToken, dataBaseName, timeout);
            } else {
                recordExporterFailure(compositeKey, shutdownToken, dataBaseName, ex, FailurePoint.SESSION);
            }
        } catch (Error e) { // NOSONAR java:S1181 - см. комментарий
            // Отказ сессии, как и исключение: причина на экране, пауза с удвоением, цикл продолжается.
            // Program не ловит Error на старте процесса — там процесс уже не жилец; здесь же Error
            // (LinkageError, StackOverflowError — OutOfMemoryError гасит JVM флагом запуска) ломает
            // одну сессию, а пропущенный насквозь, он молча обрывал цикл экспортёра (#134, ADR-0013).
            recordExporterFailure(compositeKey, shutdownToken, dataBaseName, e, FailurePoint.SESSION);
        } finally {
            sessionCancelled = sessionToken.get();
            sessionTokens.remove(compositeKey, sessionToken);
            // storageType выставляется до создания экспортёра, поэтому при отказе сессии
            // остаётся stale на время sleepBeforeRetry и первых строк следующей сессии.
            // Снимаем здесь, а не в createExporter: обработчики выше логируют ошибку на
            // этом же потоке и должны видеть тип хранилища.
            MdcContextManager.clearStorageType();
        }
        return sessionCancelled;
    }

    // Package-private for testing the escape decision directly.
    boolean isPoison(String compositeKey, String fileName, long endPosition) {
        Set<PoisonKey> set = poisonPositionsByExporter.get(compositeKey);
        return set != null && set.contains(new PoisonKey(fileName, endPosition));
    }

    /**
     * Counts consecutive resolution timeouts at the same event position for this exporter. After
     * {@link #MAX_POISON_RESTARTS} restarts on the same position the event is marked poison; the
     * next session's converter then skips it (deliberate single-event loss), which advances the
     * cursor past it and breaks the restart livelock. Runs on the exporter's own thread.
     *
     * <p>Counts only for the loop that owns the key ({@link #ownsKey}): a loop outliving its stop
     * would otherwise carry its streak over to the new loop of the same key, which would then skip
     * an event after fewer timeouts of its own (#117). The check sits inside the {@code compute},
     * and so does the poison mark, so a racing {@code stopSingleExporter} removes both.
     */
    // Package-private for testing the escape decision directly.
    void handleReferenceTimeout(String compositeKey, AtomicBoolean loopToken, String dataBaseName,
                                ReferenceResolutionTimeoutException timeout) {
        String fileName = timeout.getFileName();
        long endPosition = timeout.getEndPosition();
        AtomicReference<@Nullable PositionFailure> counted = new AtomicReference<>();
        timeoutFailuresByExporter.compute(compositeKey, (_, prev) -> {
            if (!ownsKey(compositeKey, loopToken)) {
                return prev;
            }
            PositionFailure next = prev != null && prev.fileName().equals(fileName) && prev.endPosition() == endPosition
                    ? new PositionFailure(fileName, endPosition, prev.count() + 1)
                    : new PositionFailure(fileName, endPosition, 1);
            counted.set(next);
            if (next.count() < MAX_POISON_RESTARTS) {
                return next;
            }
            poisonPositionsByExporter
                    .computeIfAbsent(compositeKey, _ -> ConcurrentHashMap.newKeySet())
                    .add(new PoisonKey(fileName, endPosition));
            return null;
        });

        PositionFailure updated = counted.get();
        if (updated == null) {
            logger.info("Reference resolution timed out for {} after its exporter {} was stopped; not counted",
                    dataBaseName, compositeKey);
            return;
        }
        if (updated.count() >= MAX_POISON_RESTARTS) {
            logger.error("Reference resolution timed out {} times for {} at file '{}' position {}; "
                            + "marking the event as poison — it will be SKIPPED (data loss) on the next "
                            + "session so export can progress. Fix the underlying .lgf reference.",
                    updated.count(), dataBaseName, fileName, endPosition);
        } else {
            logger.warn("Reference resolution timed out for {} at file '{}' position {} "
                            + "(attempt {}/{}); restarting session to re-read from cursor.",
                    dataBaseName, fileName, endPosition, updated.count(), MAX_POISON_RESTARTS);
        }
    }

    /**
     * Releases the exporter's bookkeeping when its loop ends on its own (configuration error,
     * cancellation from inside the session) — the path {@link #stopSingleExporter} never sees —
     * and rolls back a start whose task could not be submitted. The two are mutually exclusive:
     * {@code stopSingleExporter} removes the key unconditionally, this method only if the key
     * still carries <em>this</em> loop's token.
     *
     * <p>The whole release is one {@code computeIfPresent} on {@code runExporters}, so the key is
     * ours until the last removal: a start in the meantime finds it taken and refuses
     * ({@code containsKey}, {@code putIfAbsent} in {@code startSingleExporter}), and the removal in
     * {@code stopSingleExporter} waits on the same key. Cleaning up after the key is released
     * would let a loop started in that instant lose its name, storage, binding and — worst — its
     * session token, leaving a session nobody can cancel (#117). Metrics go the same way: removed
     * outside, they could take the meters a newcomer has just registered under the same database
     * name. Nothing here touches {@code runExporters}, which a nested update would forbid.
     *
     * <p>The price is real work under the lock of one {@code ConcurrentHashMap} bin — against its
     * advice to keep such computations short: {@code ExportMetrics#unregisterExporter} walks the
     * meter maps, takes {@code queueGaugeLock} and removes meters from the registry. Accepted: it
     * blocks only this key's bin, only while its loop exits, and there is no lock cycle — nothing
     * under those locks writes {@code runExporters}, and {@link #ownsKey} is a plain {@code get}.
     *
     * <p>The session token is not removed here: this loop's own was removed by its session
     * ({@code runSessionWithErrorHandling}), so any token under the key belongs to someone else.
     *
     * <p>Not guaranteed on {@link #stop()}: it clears {@code runExporters} outright, so a loop that
     * reaches this method afterwards no longer owns the key and skips the removal. Acceptable — the
     * context goes down with the registry — and intentional, so it is not an overlooked path.
     */
    private void releaseOwnership(String compositeKey, AtomicBoolean shutdownToken) {
        AtomicBoolean released = new AtomicBoolean();
        runExporters.computeIfPresent(compositeKey, (_, current) -> {
            if (current != shutdownToken) {
                return current;
            }
            unregisterExporterMetrics(exporterDatabaseNames.get(compositeKey),
                    storageQualifierOf(compositeKey, exporterStorageIds.get(compositeKey)));
            exporterDatabaseNames.remove(compositeKey);
            exporterStorageIds.remove(compositeKey);
            timeoutFailuresByExporter.remove(compositeKey);
            poisonPositionsByExporter.remove(compositeKey);
            releaseBindings(compositeKey);
            released.set(true);
            return null;
        });
        if (released.get()) {
            afterOwnershipReleasedHook.run();
        }
    }

    private void executeExporterSession(String compositeKey, String dataBaseName, File logFolder,
                                        AtomicBoolean sessionToken, AtomicBoolean loopToken,
                                        ExportContext baseContext,
                                        @Nullable String storageId,
                                        @Nullable String storageQualifier,
                                        PoisonPositions poisonPositions,
                                        PathAdmission pathAdmission) throws InterruptedException {
        runExporter(compositeKey, getStorage(dataBaseName, storageId, storageQualifier),
                dataBaseName, logFolder, sessionToken, loopToken, baseContext, poisonPositions, pathAdmission);
    }

    private void runExporter(String compositeKey, EventLogWriter storage, String dataBaseName, File logFolder,
                             AtomicBoolean sessionToken, AtomicBoolean loopToken, ExportContext baseContext,
                             PoisonPositions poisonPositions, PathAdmission pathAdmission) throws InterruptedException {
        // Владение storage переходит к экспортёру при успешном создании: его закроет
        // EventLogExporter.close(). Закрывать storage здесь нельзя — при исчерпании
        // бюджета shutdown close() возвращает управление, пока поток-закрыватель ещё
        // жив, и второй close() вошёл бы в writer параллельно первому.
        try (EventLogExporter exporter = createExporter(storage, dataBaseName, logFolder, baseContext, poisonPositions)) {
            exporter.setObservationRegistry(observationRegistry.get());
            exporter.setWorkAdmission(new PerPathWorkAdmission(pathAdmission));
            // Здоровая сессия из start() не возвращается вовсе, поэтому отказ кончается не по её
            // возврату, а изнутри start() — там, где сессия дошла до работы (GLOSSARY.md). Не раньше:
            // хранилища Elasticsearch и OpenSearch подключаются лениво, при чтении курсора, и
            // недоступный узел отказывает уже внутри start(); причина, снятая до него, мигала бы на
            // каждой попытке (#110). Серии это не касается, у неё правила спеки. ADR-0004, п. 3.
            exporter.setOnReachedWork(() -> endFailure(compositeKey, loopToken));
            exporter.start(sessionToken);
        }
    }

    /**
     * Собирает экспортёр для сессии.
     *
     * <p>При отказе закрывает {@code storage}: до возврата из этого метода writer'ом
     * ещё никто не владеет, и закрыть его больше некому. Окно достижимо — конструктор
     * {@code EventLogExporter} валидирует настройки и бросает при некорректных.
     * Без этого закрытия каждая итерация цикла ретрая утекала бы writer'ом.
     *
     * <p>Ловится {@code RuntimeException} и {@link Error}: ни подготовка настроек, ни
     * резолв типа хранилища, ни конструктор экспортёра checked-исключений не объявляют, а
     * {@code Error} — например, {@code NoClassDefFoundError} класса, который экспортёр грузит
     * впервые, — утёк бы хранилищем со всеми его потоками так же, как исключение (#134).
     */
    private EventLogExporter createExporter(EventLogWriter storage, String dataBaseName,
                                            File logFolder, ExportContext baseContext,
                                            PoisonPositions poisonPositions) {
        try {
            EventLogExporterSettings settings = createExporterSettings(logFolder);
            settings.setPoisonPositions(poisonPositions);
            ParserMetrics pm = this.parserMetrics.get();
            ConverterMetrics cm = this.converterMetrics.get();
            EventPresentationMapper mapper = this.presentationMapper;
            // Пусто только после stop(): у цикла, пережившего принудительную остановку, сессия уже отменена. Её
            // читатель, если начнёт читать, заведёт своё наблюдение и закроет его вместе с собой.
            FolderWatchHub watch = this.folderWatch.get();
            com.onec.log.core.EventLogReaderFactory readerFactory =
                    (s, p) -> new EventLogReaderAdapter(s, p, converter, pm, cm, mapper, watch);

            String resolvedStorageType = StorageDestinationResolver.resolve(storage);
            MdcContextManager.setStorageType(resolvedStorageType);

            StorageType storageType = resolveStorageType(resolvedStorageType);
            ExportContext sessionContext = new ExportContext(
                    baseContext.exporterId(), dataBaseName, null, storageType,
                    baseContext.storageQualifier());

            Logger exporterLogger = LoggerFactory.getLogger(EventLogExporter.class);
            return new EventLogExporter(settings, storage,
                    storage instanceof com.onec.log.core.EventLogPositionReader positionReader ? positionReader : null,
                    readerFactory, exporterLogger, exportMetrics.get(), sessionContext);
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - закрыть хранилище и пробросить, см. javadoc
            closeStorageSafely(storage, dataBaseName);
            throw e;
        }
    }

    private static StorageType resolveStorageType(String resolvedStorageType) {
        try {
            return StorageType.fromString(resolvedStorageType);
        } catch (IllegalArgumentException _) {
            logger.warn("Unknown storage type '{}', defaulting to NONE", resolvedStorageType);
            return StorageType.NONE;
        }
    }

    private void closeStorageSafely(EventLogWriter storage, String dataBaseName) {
        try {
            storage.close();
        } catch (Exception e) {
            logger.warn("Failed to close storage for database: {}", dataBaseName, e);
        }
    }

    private EventLogExporterSettings createExporterSettings(File logFolder) {
        EventLogExporterSettings settings = new EventLogExporterSettings();
        settings.setLogFolder(logFolder.getAbsolutePath());
        settings.setCollectedFactor(configuration.getCollectedFactor());
        settings.setLoadArchive(configuration.isLoadArchive());
        settings.setPortion(configuration.getPortion());
        settings.setReadingTimeout(configuration.getReadingTimeout());
        settings.setRotationDrainTimeoutMs(configuration.getRotationDrainTimeoutMs());
        settings.setTimeZone(ZoneId.of(configuration.getTimeZone() == null || configuration.getTimeZone().isEmpty()
                ? ZoneId.systemDefault().getId() : configuration.getTimeZone()));
        settings.setWritingMaxDop(configuration.getWritingMaxDop());
        settings.setSkipEventsBeforeDate(configuration.getSkipEventsBeforeDate());
        settings.setRetryAttempts(configuration.getRetryAttempts());
        settings.setRetryBaseDelayMs(configuration.getRetryBaseDelayMs());
        settings.setShutdownGracefulTimeoutSec(configuration.getShutdownGracefulTimeoutSec());
        settings.setShutdownForceTimeoutSec(configuration.getShutdownForceTimeoutSec());
        settings.setIdlePauseMs(configuration.getIdlePauseMs());
        settings.setReferenceResolutionTimeoutSec(configuration.getReferenceResolutionTimeoutSec());
        settings.setLgfCacheMaxSize(configuration.getLgfCacheMaxSize());
        settings.setLgfCacheTtlSec(configuration.getLgfCacheTtlSec());
        settings.setBusyLeaseMs(configuration.getBusyLeaseMs());
        return settings;
    }

    private boolean waitUntilEnabled(AtomicBoolean shutdownToken) {
        if (configuration.isEnabled()) {
            return true;
        }
        logger.debug("Export is disabled, waiting for enabled flag");
        enabledLock.lock();
        try {
            while (!configuration.isEnabled() && !shutdownToken.get() && !Thread.currentThread().isInterrupted()) {
                if (!enabledCondition.await(SLEEP_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    logger.trace("Timed out waiting for enabled flag, rechecking...");
                }
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            enabledLock.unlock();
        }
        return configuration.isEnabled() && !shutdownToken.get() && !Thread.currentThread().isInterrupted();
    }

    void signalEnabledChanged() {
        enabledLock.lock();
        try {
            enabledCondition.signalAll();
        } finally {
            enabledLock.unlock();
        }
    }

    /**
     * Пауза перед следующей сессией: не меньше {@code restart-delay-sec} и не раньше конца паузы
     * повторной попытки, если она идёт.
     *
     * <p>Пауза перечитывается на каждом шаге ожидания, а не берётся один раз: явный старт оператором
     * ({@link #bringRetryForward}) снимает её, пока цикл спит, и цикл обязан проснуться, не
     * досыпая до прежнего срока. Базовый минимум остаётся и тогда — от него зависят перезапуски без
     * отказа (таймаут разрешения ссылок), у которых паузы нет вовсе.
     */
    private void sleepBeforeRetry(String compositeKey, AtomicBoolean shutdownToken) {
        Instant floor = clock.instant().plusSeconds(configuration.getRestartDelaySec());
        try {
            while (!shutdownToken.get() && !Thread.currentThread().isInterrupted()) {
                Instant wakeAt = floor;
                FailureState failure = exporterFailures.get(compositeKey);
                if (failure != null && failure.retryNotBefore().isAfter(wakeAt)) {
                    wakeAt = failure.retryNotBefore();
                }
                long remainingMs = Duration.between(clock.instant(), wakeAt).toMillis();
                if (remainingMs <= 0) {
                    return;
                }
                Thread.sleep(Math.min(remainingMs, SLEEP_CHECK_INTERVAL_MS));
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private EventLogWriter getStorage(String dataBaseName, @Nullable String storageId,
                                      @Nullable String storageQualifier) {
        return storageFactory.createStorage(dataBaseName, storageId, storageQualifier);
    }

    /**
     * Applies configuration changes to running exporters.
     *
     * <p>Updates the dynamic semaphore permits if {@code maxConcurrentExporters} changed,
     * then cancels all active sessions so they restart with updated settings.
     * Sleeping exporters (between sessions) will pick up new settings on next iteration.
     */
    public void applyConfigurationChanges() {
        if (!running.get()) {
            logger.debug("Configuration changes ignored: manager is not running");
            return;
        }

        int newMax = configuration.getMaxConcurrentExporters() > 0
                ? configuration.getMaxConcurrentExporters()
                : DEFAULT_MAX_CONCURRENT_EXPORTERS;
        int oldMax = exporterSemaphore.getMaxPermits();
        if (newMax != oldMax) {
            exporterSemaphore.setMaxPermits(newMax);
            logger.info("Updated maxConcurrentExporters: {} -> {}", oldMax, newMax);
        }

        signalEnabledChanged();

        int cancelled = 0;
        for (AtomicBoolean sessionToken : sessionTokens.values()) {
            sessionToken.set(true);
            cancelled++;
        }

        if (configuration.isEnabled()) {
            int lifted = bringFailingRetriesForward();
            if (lifted > 0) {
                logger.info("Configuration reload: {} active session(s) will restart, retry pause lifted for {} failing exporter(s)",
                        cancelled, lifted);
            } else {
                logger.info("Configuration reload: {} active session(s) will restart with new settings", cancelled);
            }
        } else {
            logger.info("Export disabled: {} active session(s) will pause after current batch", cancelled);
        }

        recordConfigReload();
    }

    @Override
    public void close() {
        stop();
    }

    private void recordExporterStarted() {
        ManagerMetrics m = this.metrics.get();
        if (m != null) {
            m.recordExporterStarted();
        }
    }

    private void recordExporterStopped() {
        ManagerMetrics m = this.metrics.get();
        if (m != null) {
            m.recordExporterStopped();
        }
    }

    /** Где отказал экспортёр — от этого зависит только полная запись в логе. */
    private enum FailurePoint {
        /** Конфигурация хранилища не разрешилась; цикл выходит. */
        CONFIGURATION,
        /** Сессия отказала непредвиденно, чаще всего — конструктор хранилища; цикл повторяет её сам. */
        SESSION,
        /** Задача экспортёра оборвалась мимо обработки сессии. */
        TASK
    }

    /**
     * Записывает отказ экспортёра, назначает паузу повторной попытки, пишет лог и растит счётчик
     * ошибок — вместе, одним вызовом.
     *
     * <p>Инвариант спеки: <em>причина видна тогда и только тогда, когда растёт
     * {@code onec.log.manager.exporters.errors}</em>. Держится тем, что оба действия живут здесь и
     * других вызовов {@code ManagerMetrics#recordExporterError()} в классе нет. Ветки «нам сказали
     * остановиться» и таймаут разрешения ссылок сюда не заходят — граница проведена и объяснена в
     * {@link #runSessionWithErrorHandling}, второй классификации рядом быть не должно.
     *
     * <p>Пишет только цикл, владеющий ключом ({@link #ownsKey}), — и запись, и счётчик. Остановка по
     * ключу поток цикла не прерывает, и отказ доживающей сессии иначе лёг бы на новый цикл того же
     * ключа: здоровый экспортёр остался бы в отказе, дошедшая до работы сессия его больше не снимет
     * (#117). Проверка — внутри {@code compute}: {@code stopSingleExporter} снимает ключ раньше,
     * чем забывает запись, и запись либо видит свой токен и снимается следом, либо не пишется.
     *
     * <p>Начало серии не сдвигается при повторе, даже если текст причины сменился: оператору нужен
     * момент, с которого экспортёр перестал писать, а не момент последней смены диагноза. Новую
     * серию начинает только отказ после её сброса оператором ({@link #bringRetryForward}).
     * После {@link #endFailure} серия продолжается — плата, оговорённая спекой #82: первый
     * сбой после долгой работы получает накопленную паузу, а не базовую.
     *
     * <p>Имя информационной базы, наоборот, обновляется вместе с причиной: запись описывает
     * последнюю попытку целиком, а состав кластера мог быть перечитан и инфобаза переименована, не
     * прерывая серии.
     *
     * <p>Лог решается здесь, а не у вызывающих: прежняя причина известна только внутри
     * {@code compute}, и правило обязано быть одним для всех мест вызова. Сравнивается с
     * <em>видимой</em> причиной — у экспортёра, который между отказами дошёл до работы, её нет, и
     * его следующий отказ это новый инцидент, а не повтор.
     */
    private void recordExporterFailure(String compositeKey, AtomicBoolean loopToken, String dataBaseName,
                                       Throwable cause, FailurePoint point) {
        String reason = describeFailure(cause);
        Instant now = clock.instant();
        AtomicBoolean owned = new AtomicBoolean();
        AtomicReference<@Nullable String> shownBefore = new AtomicReference<>();
        FailureState recorded = exporterFailures.compute(compositeKey, (_, previous) -> {
            if (!ownsKey(compositeKey, loopToken)) {
                return previous;
            }
            owned.set(true);
            // Счётчик — раньше записи: кто увидел причину, увидит и выросший счётчик. Обратное не
            // обещано — между ними счётчик уже вырос, а причины ещё нет. Внутри compute, а не до
            // него: растёт он только у владельца ключа, а владение решается здесь.
            ManagerMetrics m = this.metrics.get();
            if (m != null) {
                m.recordExporterError();
            }
            shownBefore.set(previous == null ? null : previous.reason());
            return FailureState.afterFailure(previous, dataBaseName, reason, now, this::retryPauseAfter);
        });
        if (!owned.get()) {
            // Отказ цикла, который ключом уже не владеет, — не отказ экспортёра (GLOSSARY.md, «Выход
            // цикла экспортёра»): ключ уже не его, возможно, уже нового цикла. Отказ сессии здесь
            // ожидаем — остановлена сессия, которая ещё не дочитала курсор с недоступного
            // хранилища, — и пишется одной строкой. Обрыв задачи не ожидаем никогда: он
            // пишется полностью, хотя и не записывается.
            if (point == FailurePoint.TASK) {
                logger.error("Exporter task for {} terminated unexpectedly; the key is no longer its own, not recorded",
                        compositeKey, cause);
            } else {
                logger.info("Exporter {} of {} failed after it was stopped; not recorded: {}",
                        compositeKey, dataBaseName, reason);
            }
            return;
        }
        logFailure(compositeKey, cause, point, reason.equals(shownBefore.get()), Objects.requireNonNull(recorded));
    }

    /**
     * Пауза повторной попытки после {@code attempts}-й неуспешной попытки подряд: первая равна
     * {@code restart-delay-sec}, каждая следующая вдвое длиннее, но не длиннее
     * {@code max-restart-delay-sec}.
     */
    private Duration retryPauseAfter(int attempts) {
        long max = configuration.getMaxRestartDelaySec();
        long pause = configuration.getRestartDelaySec();
        // Удвоение до потолка, а не сдвиг на attempts - 1: число попыток подряд не ограничено, и
        // сдвиг переполнился бы. Цикл короткий — он кончается, едва пауза дошла до потолка.
        for (int i = 1; i < attempts && pause < max; i++) {
            pause *= 2;
        }
        return Duration.ofSeconds(Math.min(pause, max));
    }

    /**
     * Лог отказа: полная запись при появлении и смене причины, одна строка при повторе.
     *
     * <p>Повтор — та же причина, что сейчас на экране. Стектрейс уже был при её появлении, а строка
     * несёт то, чего в нём нет: сколько попыток подряд, с какого момента и когда следующая. Текст
     * сравнивается как есть — причина с изменчивой частью («timed out after 5003 ms») на каждой
     * попытке будет сменой. Нормализация однажды склеила бы две разные причины; эта плата меньше.
     *
     * <p>Отказ разрешения конфигурации и при появлении пишется одной строкой: стектрейс
     * {@code Storage not found} диагностики не несёт.
     *
     * <p>Строка повтора и строка задачи называют ключ, а не только информационную базу: одна база
     * пишется в несколько хранилищ, и решение о повторе принимается по экспортёру. Строка задачи к
     * тому же может прийти вне MDC-контекста экспортёра: отказ до цикла ловит сама задача.
     */
    private static void logFailure(String compositeKey, Throwable cause, FailurePoint point,
                                   boolean repeated, FailureState recorded) {
        String dataBaseName = recorded.databaseName();
        if (repeated) {
            logger.warn("Exporter {} of {} is still failing: attempt {} in a row since {}, next attempt in {} s: {}",
                    compositeKey, dataBaseName, recorded.attempts(), recorded.since(),
                    Duration.between(recorded.lastAttempt(), recorded.retryNotBefore()).toSeconds(),
                    recorded.reason());
            return;
        }
        switch (point) {
            case CONFIGURATION -> logger.error("Configuration error for exporter {}: {}",
                    dataBaseName, cause.getMessage());
            case SESSION -> logger.error("Failed to execute EventLogExporter for database: {}",
                    dataBaseName, cause);
            case TASK -> logger.error("Exporter task for {} terminated unexpectedly", compositeKey, cause);
        }
    }

    /**
     * Текст причины: класс и сообщение <b>самой глубокой</b> причины, у которой сообщение есть.
     *
     * <p>Глубокой, а не верхней: отказ конструктора хранилища приезжает сюда завёрнутым
     * ({@code EventLogExporterException("Unexpected error…", cause)}), и диагноз, ради которого
     * оператор открыл дашборд, лежит в причине — «API_KEY authentication requires apiKey», а не
     * «Unexpected error». Обычно это корень; у ClickHouse — всегда, и так и должно остаться: его
     * обёртки несут изменчивые queryId и длительность, и строка повтора из #87 держится на том, что
     * текст от попытки к попытке не меняется.
     *
     * <p>Но не корень без сообщения: таймаут чтения курсора у Elasticsearch и OpenSearch —
     * {@code TimeoutException} из {@code CompletableFuture.get(timeout)}, у которой сообщения нет,
     * и суть лежит в обёртке над ней — «Timed out after 5s reading event log position» (#110).
     * Сообщением не считается пересказ причины: обёртка, построенная из одной причины, получает
     * {@code cause.toString()}, и в тексте оказалось бы имя класса вместо сути. Если сообщения нет
     * ни у кого, текст — класс корня. Класс отдельным полем не хранится, он здесь же (ADR-0004).
     */
    // Package-private so the reason text rule can be pinned without running a whole session.
    static String describeFailure(Throwable cause) {
        return ExceptionUtils.describeFailure(cause);
    }

    /**
     * Отказ кончился: сессия дошла до работы — прочитала курсор и открыла журнал (GLOSSARY.md). Причина
     * уходит с экрана, и экспортёр перестаёт числиться в отказе ({@link FailureState#isFailing()}).
     * Зовётся из потока сессии изнутри {@code EventLogExporter#start}; отказ, случившийся раньше этой
     * точки, её не проходит, и причина держится до его записи без провала (#110).
     *
     * <p>Серию ({@link FailureState#since()}, {@link FailureState#attempts()}) не трогает: дошедшая
     * до работы сессия ещё не доказательство того, что экспортёр пишет — доказательством был бы
     * доехавший пакет, а сигнала о нём из экспортёра в менеджер сегодня нет.
     */
    private void endFailure(String compositeKey, AtomicBoolean loopToken) {
        // Только владелец ключа: дошедшая до работы сессия остановленного цикла сняла бы причину
        // нового цикла того же ключа (#117).
        exporterFailures.computeIfPresent(compositeKey, (_, previous) ->
                ownsKey(compositeKey, loopToken) && previous.isFailing()
                        ? previous.withoutReason()
                        : previous);
    }

    /**
     * Забывает отказ целиком — и запись, и серию.
     *
     * <p>Ровно два случая: остановка экспортёра по ключу ({@link #stopSingleExporter}) — здесь, без
     * условий: намерение оператора снимает запись, чья бы она ни была, — и сессия, вернувшая
     * управление без исключения («успешная сессия» спеки #82), — {@link #forgetFailureAfterSession},
     * только у владельца ключа. Выход цикла — не случай (ADR-0004, п. 3).
     */
    private void forgetExporterFailure(String compositeKey) {
        exporterFailures.remove(compositeKey);
    }

    /**
     * Забывает отказ после сессии, вернувшей управление без исключения, — если цикл этой сессии
     * ещё владеет ключом. Остановленная сессия возвращается так же, и без проверки забыла бы запись
     * и серию нового цикла того же ключа (#117).
     */
    private void forgetFailureAfterSession(String compositeKey, AtomicBoolean loopToken) {
        exporterFailures.computeIfPresent(compositeKey,
                (_, previous) -> ownsKey(compositeKey, loopToken) ? null : previous);
    }

    /**
     * Владеет ли цикл с этим токеном ключом сейчас.
     *
     * <p>Единственное правило записи по ключу из потока цикла: остановка по ключу снимает ключ, но
     * поток не прерывает, и доживающий цикл пишет по ключу, который уже не его — возможно, уже
     * нового цикла того же ключа (#117). Вызывается изнутри {@code compute} той карты, в которую
     * пишет, — тогда между проверкой и записью остановка не вклинится: она снимает ключ раньше,
     * чем трогает эти карты.
     */
    private boolean ownsKey(String compositeKey, AtomicBoolean loopToken) {
        return runExporters.get(compositeKey) == loopToken;
    }

    /**
     * Отказы экспортёров на момент вызова, по композитному ключу.
     *
     * <p>Pull-контракт той же формы, что {@link #getActiveExporters()},
     * {@link #getRunningExporterKeys()} и {@link #getExporterDatabaseNames()}: сервер опрашивает его
     * при сборке ответа. Push-уведомления отвергнуты — ADR-0004.
     *
     * <p>Тексты причин <b>не замаскированы</b>; см. {@link ExporterFailure}.
     *
     * @return неизменяемый снимок отображения композитного ключа на отказ
     */
    public Map<String, ExporterFailure> getExporterFailures() {
        Map<String, ExporterFailure> visible = new HashMap<>();
        exporterFailures.forEach((key, state) -> {
            ExporterFailure failure = state.toExporterFailure();
            if (failure != null) {
                visible.put(key, failure);
            }
        });
        return Map.copyOf(visible);
    }

    /**
     * Число экспортёров в отказе на момент вызова — столько же ключей, сколько вернул бы
     * {@link #getExporterFailures()}.
     *
     * <p>Считаются показываемые отказы, а не серии: серию снимает только возврат сессии, а здоровая
     * сессия не возвращается, так что счёт по сериям у починенного экспортёра не обнулялся бы
     * никогда. Отдельный метод, а не размер снимка, — ради гейджа, который читается на каждый
     * scrape: числу не нужны ни копия карты, ни запись на каждый ключ.
     *
     * @return число ключей, чья причина отказа сейчас показывается
     */
    public int getFailingExportersCount() {
        int failing = 0;
        for (FailureState state : exporterFailures.values()) {
            if (state.isFailing()) {
                failing++;
            }
        }
        return failing;
    }

    private void recordConfigReload() {
        ManagerMetrics m = this.metrics.get();
        if (m != null) {
            m.recordConfigReload();
        }
    }

    private static void closeWatcherSafely(@Nullable ClstWatcher watcher) {
        if (watcher == null) {
            return;
        }
        try {
            watcher.close();
        } catch (Exception e) {
            logger.warn("Failed to close watcher", e);
        }
    }

    /**
     * Semaphore subclass that supports dynamic permit adjustment.
     * Exposes {@link Semaphore#reducePermits(int)} (which is protected in {@link java.util.concurrent.Semaphore})
     * and tracks the configured maximum.
     */
    static final class DynamicSemaphore extends Semaphore {

        private final ReentrantLock permitsLock = new ReentrantLock();
        private int maxPermits;

        DynamicSemaphore(int permits) {
            super(permits, true); // fair: waiting paths are served in arrival order (W-12 fairness)
            this.maxPermits = permits;
        }

        void setMaxPermits(int newMax) {
            permitsLock.lock();
            try {
                int delta = newMax - this.maxPermits;
                this.maxPermits = newMax;
                if (delta > 0) {
                    release(delta);
                } else if (delta < 0) {
                    reducePermits(-delta);
                }
            } finally {
                permitsLock.unlock();
            }
        }

        int getMaxPermits() {
            permitsLock.lock();
            try {
                return maxPermits;
            } finally {
                permitsLock.unlock();
            }
        }
    }
}
