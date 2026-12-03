package com.onec.log.server.service;

import com.onec.log.core.StorageType;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.ExporterFailure;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.onec.log.manager.ExporterKey;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * Provides real-time export status information for REST API and WebSocket consumers.
 *
 * <p>Resolves the active storage type from Micrometer metrics tags with a fallback
 * to {@link OnecLogProperties} configuration. Calculates events-per-second rate
 * from counter deltas between successive calls.
 */
@Service
public class ExportStatusService {

    private static final String EXPORTED_COUNTER_NAME = "onec.log.events.exported";
    private static final String LOST_COUNTER_NAME = "onec.log.events.lost";
    private static final String QUEUE_SIZE_GAUGE_NAME = "onec.log.queue.size";
    private static final String QUEUE_CAPACITY_GAUGE_NAME = "onec.log.queue.capacity";
    private static final String DESTINATION_TAG = "destination";
    private static final String EXPORTER_TAG = "exporter";
    // Статусы строки экспортёра. Три из них видны пакету: по ним RegistrationStatusService читает
    // строки снимка, и второй экземпляр этих литералов разошёлся бы с первым молча. Статус самой
    // регистрации — другой словарь, он живёт в ExporterRegistrationDto.
    static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_IDLE = "IDLE";
    static final String STATUS_WAITING = "WAITING";
    static final String STATUS_ERROR = "ERROR";
    private static final Pattern HEX_SUFFIX = Pattern.compile("[0-9a-f]+");

    private final Optional<ExportersManager> exportersManager;
    private final Optional<ActiveStorageProvider> activeStorageProvider;
    private final Optional<StorageService> storageService;
    private final Optional<RegistrationLaunchFailureStore> launchFailureStore;
    private final MeterRegistry meterRegistry;
    private final String configuredStorageType;

    private final Map<String, RateSnapshot> rateSnapshots = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastExportTimes = new ConcurrentHashMap<>();
    private final AtomicReference<RateSnapshot> totalRateSnapshot =
            new AtomicReference<>(new RateSnapshot(0, System.nanoTime()));

    /** How long a computed snapshot is served before the next caller recomputes it. */
    static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(1);

    /**
     * How long a caller waits for the first snapshot before recomputing without the lock. Only ever
     * reached on a cold cache; a recompute normally takes single-digit milliseconds.
     */
    static final long COLD_START_WAIT_MS = 200;

    private final AtomicReference<CachedStatus> statusCache = new AtomicReference<>();

    /**
     * Held by the single recomputing thread. A lock rather than a flag because the cold start needs
     * both halves of mutual exclusion: {@code tryLock} lets a late caller walk away with the previous
     * snapshot without blocking, and ownership is unambiguous, so no one releases a flag it never took.
     */
    private final ReentrantLock recomputeLock = new ReentrantLock();

    private record CachedStatus(StatusDto status, long computedNanos) {
    }

    /**
     * Состояние менеджера на момент пересчёта: по одному снимку каждой карты, а не по вызову на
     * строку.
     *
     * <p>Число выполняющихся читается отдельным методом менеджера, а не выводится из
     * {@link #runningKeys()}: это два разных вопроса к менеджеру («сколько» и «этот ли»), и
     * подменять первый вторым — молча менять контракт заодно с перестановкой.
     *
     * <p>Все пять карт и наборов менеджер отдаёт через {@code copyOf}, поэтому вызов на экспортёра
     * превращал сборку списка в квадрат по их числу — и тем заметнее, чем больше экспортёров в
     * отказе, то есть ровно тогда, когда дашборд нужен.
     *
     * <p><b>Снимок не атомарен между картами.</b> Чтения идут одно за другим, и между ними
     * экспортёр может выйти из цикла: ключ окажется, например, уже без имени, но ещё среди
     * активных. Это терпится сознательно — окно в микросекунды на фоне секундного кеша снимка и
     * двухсекундной рассылки; согласованное чтение стоило бы нового публичного контракта у
     * менеджера. Задвоить строку перекос не может: склейка идёт по ключу, а имя у ключа без живой
     * сессии разрешается запасным путём.
     */
    private record ManagerSnapshot(Set<String> activeKeys,
                                   Set<String> runningKeys,
                                   int runningCount,
                                   Map<String, String> databaseNames,
                                   Map<String, String> storageIds,
                                   Map<String, ExporterFailure> failures,
                                   int watchersReadFailed) {

        /** Менеджера в контексте нет: экспорт выключен, показывать нечего. */
        static final ManagerSnapshot EMPTY =
                new ManagerSnapshot(Set.of(), Set.of(), 0, Map.of(), Map.of(), Map.of(), 0);

        static ManagerSnapshot of(ExportersManager manager) {
            return new ManagerSnapshot(manager.getActiveExporters(),
                    manager.getRunningExporterKeys(),
                    manager.getRunningExportersCount(),
                    manager.getExporterDatabaseNames(),
                    manager.getExporterStorageIds(),
                    manager.getExporterFailures(),
                    manager.getFailingReadWatchersCount());
        }
    }

    /**
     * Реестр метрик на момент пересчёта — всё, что сборке нужно от счётчиков и гейджей
     * экспортёров, прочитанное <b>одним</b> проходом через {@link MeterRegistry#forEachMeter} (#95).
     *
     * <p>Построчных обращений к реестру нет: сложность сборки снимка по реестру — O(число метрик),
     * а не O(строк × метрик).
     *
     * @param totalExported           сумма всех счётчиков экспортированных событий
     * @param totalLost               сумма всех счётчиков потерянных событий
     * @param legacyExportedTotal     сумма счётчиков без тега {@code exporter}, но с тегом
     *                                {@code destination} (fallback для экспортёра без собственных серий)
     * @param exporterNames           имена из тега экспортёра, в порядке обхода реестра
     * @param destinationByExporter   хранилище по имени экспортёра: тип из тега {@code destination}
     *                                первого его счётчика, который тег несёт
     * @param exportedByExporter      сумма счётчиков экспортированных событий по имени экспортёра
     * @param queueSizeByExporter     значение гейджа {@code onec.log.queue.size} по имени экспортёра
     * @param queueCapacityByExporter значение гейджа {@code onec.log.queue.capacity} по имени экспортёра
     * @param defaultStorageType      ответ для строки, у которой своего хранилища не нашлось: тип из
     *                                тега первого счётчика, который его несёт, иначе настроенный
     */
    private record MetricsSnapshot(long totalExported,
                                   long totalLost,
                                   long legacyExportedTotal,
                                   Set<String> exporterNames,
                                   Map<String, String> destinationByExporter,
                                   Map<String, Long> exportedByExporter,
                                   Map<String, Double> queueSizeByExporter,
                                   Map<String, Double> queueCapacityByExporter,
                                   String defaultStorageType) {

        /** Хранилище экспортёра по реестру: тег его собственного счётчика, иначе общий ответ. */
        String storageFor(String exporterName) {
            return destinationByExporter.getOrDefault(exporterName, defaultStorageType);
        }

        /** Сумма счётчиков экспортёра; если собственных счётчиков нет — сумма legacy-счётчиков. */
        long exportedFor(String exporterName) {
            Long specific = exportedByExporter.get(exporterName);
            return specific != null ? specific : legacyExportedTotal;
        }

        /** Заполнение очереди [0.0, 1.0] по гейджам экспортёра. */
        double queueFillFor(String exporterName) {
            double capacity = queueCapacityByExporter.getOrDefault(exporterName, 0.0);
            if (capacity <= 0) {
                return 0.0;
            }
            double size = queueSizeByExporter.getOrDefault(exporterName, 0.0);
            return Math.min(1.0, size / capacity);
        }
    }

    /**
     * Результат сборки: строки списка плюс то, что по ним посчитано.
     *
     * @param exporters      строки: сначала активные ключи, затем найденные только в реестре
     *                       метрик, затем отказавшие без живой сессии
     * @param names          имена всех строк — по ним чистится состояние, ключуемое именем
     * @param idleCount      строки, пришедшие только из реестра метрик
     * @param failingCount   строки со статусом {@link #STATUS_ERROR}. Совпадает с числом записей об
     *                       отказе в снимке: этот статус ставится ровно там, где есть запись, а
     *                       каждый отказавший ключ даёт ровно одну строку — с живой сессией или без
     * @param failureSummary причина отказа одного из экспортёров, с его именем и числом остальных,
     *                       или {@code null}, если отказов нет
     */
    private record AssembledExporters(List<ExporterStatusDto> exporters, Set<String> names, int idleCount,
                                      int failingCount, @Nullable String failureSummary) {

        int total() {
            return exporters.size();
        }
    }

    @Autowired
    public ExportStatusService(Optional<ExportersManager> exportersManager,
                               Optional<ActiveStorageProvider> activeStorageProvider,
                               Optional<StorageService> storageService,
                               Optional<RegistrationLaunchFailureStore> launchFailureStore,
                               MeterRegistry meterRegistry,
                               OnecLogProperties properties) {
        this.exportersManager = Objects.requireNonNull(exportersManager);
        this.activeStorageProvider = Objects.requireNonNull(activeStorageProvider);
        this.storageService = Objects.requireNonNull(storageService);
        this.launchFailureStore = Objects.requireNonNull(launchFailureStore);
        this.meterRegistry = Objects.requireNonNull(meterRegistry);
        this.configuredStorageType = resolveStorageTypeFromProperties(
                Objects.requireNonNull(properties));
    }

    public ExportStatusService(Optional<ExportersManager> exportersManager,
                               Optional<ActiveStorageProvider> activeStorageProvider,
                               Optional<StorageService> storageService,
                               MeterRegistry meterRegistry,
                               OnecLogProperties properties) {
        this(exportersManager, activeStorageProvider, storageService, Optional.empty(), meterRegistry, properties);
    }

    /**
     * Returns the current export status, recomputing at most once per {@link #CACHE_TTL_NANOS}.
     *
     * <p>The cache is not an optimisation, it is the fix. Rates are derived from a
     * <em>destructive</em> read: {@code getAndSet}/{@code put} replace the previous snapshot, so two
     * concurrent callers — the 2-second WebSocket broadcaster and any {@code GET /api/status} — used
     * to consume each other's baseline. The second caller measured a window of about a millisecond,
     * reported {@code eventsPerSecond ≈ 0}, and left the broadcaster with the same ruined baseline.
     * The busier the dashboard, the more stably the rate read zero. The same applies to
     * {@code retainAll}, which could drop a snapshot another caller had just installed.
     *
     * <p>Only the thread that wins the CAS recomputes; the others return the previous snapshot
     * immediately rather than blocking — a status endpoint must not queue behind a metrics scan.
     * A recompute that throws publishes nothing, so a failure cannot poison the cache; the next
     * caller simply tries again.
     *
     * <p>Consequence to be aware of: the rate window floats between the TTL and the broadcast period
     * (1–2 s), which makes the value slightly noisier. Correctness is unaffected — the rate is
     * {@code deltaCount / deltaNanos}, normalised by the actual elapsed time.
     */
    public StatusDto getStatus() {
        CachedStatus cached = statusCache.get();
        if (isFresh(cached)) {
            return cached.status();
        }
        boolean owner = recomputeLock.tryLock();
        if (!owner) {
            if (cached != null) {
                return cached.status();
            }
            // Cold start: nothing to serve, so wait for the owner instead of computing alongside it.
            // Entering computeStatus() here would be a second destructive read of the rate baseline —
            // precisely the race this cache exists to remove — and it is reachable at the worst moment:
            // server start, when the broadcaster's first tick and the operator opening the dashboard
            // land together.
            //
            // Bounded, not indefinite. computeStatus() walks the meter registry and the exporter
            // manager — milliseconds today, but a status endpoint must not become unavailable because
            // one of them ever blocks: an unbounded lock() here would park every waiting /api/status
            // behind it, not just one. Past the deadline we degrade to the old behaviour — compute
            // without ownership — which costs a noisy first rate sample instead of a hung endpoint,
            // and only on a cold cache.
            owner = awaitRecomputeSlot();
            if (owner) {
                CachedStatus published = statusCache.get();
                if (published != null) {
                    recomputeLock.unlock();
                    return published.status();
                }
                // The owner's recompute threw and published nothing; fall through and try ourselves.
            }
        }
        try {
            StatusDto fresh = computeStatus();
            statusCache.set(new CachedStatus(fresh, System.nanoTime()));
            return fresh;
        } finally {
            if (owner) {
                recomputeLock.unlock();
            }
        }
    }

    /**
     * Waits up to {@link #COLD_START_WAIT_MS} for the recompute slot.
     *
     * @return {@code true} if the lock is held by this thread, {@code false} if it timed out or the
     *         wait was interrupted — in which case the caller computes without ownership and must not
     *         unlock.
     */
    private boolean awaitRecomputeSlot() {
        try {
            return recomputeLock.tryLock(COLD_START_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isFresh(@Nullable CachedStatus cached) {
        return cached != null && System.nanoTime() - cached.computedNanos() < CACHE_TTL_NANOS;
    }

    private StatusDto computeStatus() {
        ManagerSnapshot snapshot = exportersManager
                .map(ManagerSnapshot::of)
                .orElse(ManagerSnapshot.EMPTY);

        MetricsSnapshot metrics = readMetricsSnapshot();
        long totalExported = metrics.totalExported();
        long totalLost = metrics.totalLost();
        double eventsPerSecond = calculateTotalRate(totalExported);

        AssembledExporters list = buildExporters(snapshot, metrics);

        int runningCount = snapshot.runningCount();
        int waitingCount = Math.max(0, snapshot.activeKeys().size() - runningCount);

        // Считаются только экспортёры из двух прежних источников: у отказавшего, чей цикл вышел,
        // сессии нет, и «сервер что-то экспортирует» от его появления в списке не становится
        // правдой. Иначе поле, которое до этого тикета давало IDLE, стало бы зелёным RUNNING —
        // ровно то, от чего спека #82 защищает оператора («не принимать зелёный статус за
        // работающий экспорт»), только этажом выше.
        boolean isRunning = snapshot.activeKeys().size() + list.idleCount() > 0;

        // Состояние, ключуемое именем, живёт ровно столько, сколько имя видно в списке.
        rateSnapshots.keySet().retainAll(list.names());
        lastExportTimes.keySet().retainAll(list.names());

        return StatusDto.builder()
                .status(isRunning ? STATUS_RUNNING : STATUS_IDLE)
                .progress(isRunning ? -1.0 : 0.0)
                .processedEvents(totalExported)
                .eventsPerSecond(eventsPerSecond)
                .lostEvents(totalLost)
                .activeExporters(runningCount)
                .totalExporters(list.total())
                .waitingExporters(waitingCount + list.idleCount())
                .failingExporters(list.failingCount())
                .watchersReadFailed(snapshot.watchersReadFailed())
                .lastError(list.failureSummary())
                .exporters(list.exporters())
                .build();
    }

    /**
     * Собирает список экспортёров из трёх источников снимка: активные ключи менеджера, ключи с
     * отказом и имена, известные реестру метрик.
     *
     * <p>Ключ и имя — разные идентичности: активные и отказавшие ключуются композитным ключом,
     * метрики — именем информационной базы. Поэтому дубль между первыми двумя источниками снимается
     * по ключу, а источник метрик подавляется по именам, уже показанным первыми двумя. Одно имя на
     * два активных ключа (одна информационная база в два хранилища) даёт две строки: это разные
     * экспортёры.
     *
     * <p>Третий источник и существует ради того, что видно только через него: экспортёр, чей цикл
     * вышел по отказу разрешения конфигурации (хранилище удалено, активное не выбрано, неизвестный
     * тип), не значится ни среди активных ключей, ни в реестре метрик — он ни разу ничего не
     * записал. До появления этого источника он пропадал с экрана ровно тогда, когда сломан сильнее
     * всего.
     */
    private AssembledExporters buildExporters(ManagerSnapshot snapshot, MetricsSnapshot metrics) {
        List<ExporterStatusDto> exporters = new ArrayList<>();
        // Строки без живой сессии копятся отдельно и приклеиваются в конец: порядок списка —
        // активные, затем найденные только в метриках, затем эти, — и он зафиксирован в javadoc
        // AssembledExporters.
        List<ExporterStatusDto> exitedLoopFailures = new ArrayList<>();
        Set<String> shownNames = new LinkedHashSet<>();

        for (String key : snapshot.activeKeys()) {
            ExporterFailure failure = snapshot.failures().get(key);
            String name = resolveExporterName(snapshot, key, failure);
            shownNames.add(name);
            exporters.add(toExporterStatus(snapshot, metrics, key, name, failure));
        }

        for (Map.Entry<String, ExporterFailure> entry : snapshot.failures().entrySet()) {
            String key = entry.getKey();
            // Ключ, который есть и среди активных, строку уже получил: цикл такого экспортёра не
            // вышел, он ждёт паузу повторной попытки и повторяет сессию. Без этой проверки он
            // задвоился бы.
            if (snapshot.activeKeys().contains(key)) {
                continue;
            }
            String name = resolveExporterName(snapshot, key, entry.getValue());
            shownNames.add(name);
            exitedLoopFailures.add(toExitedLoopFailureStatus(metrics, key, name, entry.getValue()));
        }

        Map<String, RegistrationLaunchFailureStore.Failure> launchFailures =
                launchFailureStore.map(RegistrationLaunchFailureStore::findAll).orElse(Map.of());
        List<ExporterStatusDto> launchFailureRows = new ArrayList<>(launchFailures.size());
        for (RegistrationLaunchFailureStore.Failure failure : launchFailures.values()) {
            // Занимаем имя ДО прохода по реестру метрик, как exitedLoopFailures: прямая
            // регистрация, ранее писавшая события, не должна задвоиться на IDLE + ERROR.
            shownNames.add(failure.target());
            launchFailureRows.add(toLaunchFailureStatus(metrics, failure));
        }

        int idleCount = 0;
        for (String name : metrics.exporterNames()) {
            if (shownNames.add(name)) {
                exporters.add(toIdleExporterStatus(metrics, name));
                idleCount++;
            }
        }

        exporters.addAll(exitedLoopFailures);
        exporters.addAll(launchFailureRows);

        // Отказавшие отбираются по уже собранным строкам, а не набираются параллельно с ними:
        // строка уже несёт всё, что нужно сводке, — имя, ключ и замаскированную причину, — а
        // параллельный набор пришлось бы держать синхронным со сборкой руками. Список
        // exitedLoopFailures выше — про порядок вывода, а не про отбор: к этому месту он уже
        // влит в exporters.
        List<ExporterStatusDto> failing = new ArrayList<>();
        for (ExporterStatusDto exporter : exporters) {
            if (STATUS_ERROR.equals(exporter.getStatus())) {
                failing.add(exporter);
            }
        }

        return new AssembledExporters(exporters, shownNames, idleCount, failing.size(),
                summariseFailures(failing));
    }

    /**
     * Сводка отказов для верхнего поля снимка: причина одного из экспортёров с его именем, и число
     * остальных. Виновник выбирается по имени, при совпадении имён — по ключу.
     *
     * <p>По имени, а не по свежести отказа: {@code lastAttempt} меняется у каждого экспортёра в
     * своём ритме, и выбранный по нему виновник менялся бы при обновлении раз в две секунды —
     * текст было бы невозможно дочитать. Тай-брейк по ключу нужен потому, что имя не уникально:
     * одна информационная база в два хранилища — это два ключа с одним именем.
     *
     * @param failing строки в отказе; у каждой заполнена причина — её ставит тот же код, что и
     *                статус {@link #STATUS_ERROR}
     */
    private static @Nullable String summariseFailures(List<ExporterStatusDto> failing) {
        if (failing.isEmpty()) {
            return null;
        }
        ExporterStatusDto chosen = failing.stream()
                .min(Comparator.comparing(ExporterStatusDto::getName)
                        .thenComparing(ExporterStatusDto::getKey))
                .orElseThrow();
        String text = chosen.getName() + ": " + chosen.getLastError();
        int others = failing.size() - 1;
        return others > 0 ? text + " (ещё " + others + " в отказе)" : text;
    }

    /**
     * Имя информационной базы: живая карта менеджера, затем запись об отказе, затем путь.
     *
     * <p>Порядок — по свежести. Карта обновляется на каждом подъёме экспортёра; запись об отказе
     * обновляется на каждой неуспешной попытке и переживает выход цикла, когда карта уже очищена;
     * basename пути не устаревает, но у кластера 1С это UUID каталога, а не имя, которое оператор
     * знает.
     */
    private String resolveExporterName(ManagerSnapshot snapshot, String exporterKey,
                                       @Nullable ExporterFailure failure) {
        String live = snapshot.databaseNames().get(exporterKey);
        if (live != null) {
            return live;
        }
        if (failure != null) {
            return failure.databaseName();
        }
        return extractDatabaseName(ExporterKey.path(exporterKey));
    }

    /**
     * Строка экспортёра, чей цикл вышел: в менеджере от него осталась одна запись об отказе.
     *
     * <p>Скорость и заполнение очереди — нули без обращения к реестру метрик. Серии этого
     * экспортёра сняты при выходе цикла, а обращение к {@link MetricsSnapshot#exportedFor} провалилось
     * бы в {@code legacyExportedTotal} и приписало бы строке сумму счётчиков без тега экспортёра —
     * чужое число в строке сломанного экспортёра.
     *
     * <p>Время последнего экспорта, наоборот, берётся: оно живёт в памяти сервиса под именем,
     * которое пережило выход цикла вместе с записью, и отличает «писал и перестал» от «ни разу не
     * писал».
     */
    private ExporterStatusDto toExitedLoopFailureStatus(MetricsSnapshot metrics, String exporterKey,
                                                        String name, ExporterFailure failure) {
        return row(exporterKey, name, storageOfExitedLoop(metrics, exporterKey))
                .status(STATUS_ERROR)
                .queueFill(0.0)
                .eventsPerSecond(0.0)
                .lastError(failure.maskedReason())
                .failureSince(failure.since())
                .consecutiveFailures(failure.consecutiveFailures())
                .build();
    }

    /**
     * Строка для регистрации, чей синхронный запуск не состоялся (например, каталог кластера не
     * смонтирован на старте — #97): экспортёров не завелось, но отказ виден на дашборде.
     */
    private ExporterStatusDto toLaunchFailureStatus(MetricsSnapshot metrics,
                                                    RegistrationLaunchFailureStore.Failure failure) {
        String storage = failure.storageIds().isEmpty()
                ? metrics.defaultStorageType()
                : failure.storageIds().stream()
                        .map(this::resolveStorageName)
                        .distinct()
                        .collect(java.util.stream.Collectors.joining(", "));
        return row(failure.registrationId(), failure.target(), storage)
                .status(STATUS_ERROR)
                .queueFill(0.0)
                .eventsPerSecond(0.0)
                .lastError(failure.maskedReason())
                .failureSince(failure.since())
                .consecutiveFailures(failure.attempts())
                .build();
    }

    /**
     * Хранилище строки, у которой не осталось ни живой сессии, ни серий метрик.
     *
     * <p>Общей цепочкой разрешения такую строку вести незачем: её второй шаг — карта «экспортёр →
     * хранилище» из снимка реестра, а собственных счётчиков у строки без живой сессии нет по
     * построению — серии сняты при выходе цикла. Попасть в карту она может разве что по имени
     * однофамильца (имя не уникально, см. {@link #summariseFailures}), но чужое хранилище ей не
     * ответ. Прямой путь к общему ответу короче и не притворяется, что что-то ищет.
     *
     * <p>Композитный ключ несёт storageId — по нему хранилище и разрешается. Некомпозитный ключ
     * означает экспортёр без собственного хранилища: своего storageId ему не задавали, и ответ он
     * получает общий — тот же, которым заканчивает активная строка, не нашедшая себя в карте. Общий
     * ответ это «во что пишет приложение»: тип из тега destination у первого счётчика, который тег
     * несёт, и только когда таких счётчиков нет вовсе — тип из конфигурации.
     */
    private String storageOfExitedLoop(MetricsSnapshot metrics, String exporterKey) {
        String storageId = ExporterKey.storageId(exporterKey);
        // Последнее средство то же, до которого доходит активная строка без собственного
        // хранилища: ситуация одна и та же, и два разных текста на неё были бы расхождением.
        return storageId != null ? resolveStorageName(storageId) : metrics.defaultStorageType();
    }

    /**
     * Общая часть любой строки: чем экспортёр опознаётся и что у него есть независимо от того,
     * работает он, простаивает или в отказе. Остальное — скорость, очередь, статус и причину —
     * дозаполняет вызывающий: именно этим три вида строк и различаются.
     *
     * <p><b>Зовётся после {@link #calculateExporterRate}, если та вообще зовётся.</b> Расчёт
     * скорости попутно двигает {@link #lastExportTimes}, откуда здесь берётся время последнего
     * экспорта, — обратный порядок показал бы пустое время у экспортёра, который прямо сейчас
     * пишет.
     */
    private ExporterStatusDto.ExporterStatusDtoBuilder row(String exporterKey, String name, String storage) {
        return ExporterStatusDto.builder()
                .key(exporterKey)
                .name(name)
                .storage(storage)
                .lastExport(lastExportTimes.get(name));
    }

    /**
     * Читает все нужные счётчики и гейджи реестра за один проход через
     * {@link MeterRegistry#forEachMeter} (#95).
     *
     * <p>Зовётся один раз на пересчёт. Порядок обхода реестра сохраняется, поэтому «первый
     * метр с непустым тегом» значит то же, что и раньше, — для карты хранилищ, общего ответа и
     * гейджей очереди.
     */
    private MetricsSnapshot readMetricsSnapshot() {
        var totals = new Object() {
            long totalExported;
            long totalLost;
            long legacyExported;
            @Nullable String anyDestination;
        };
        Set<String> names = new LinkedHashSet<>();
        Map<String, String> destinations = new HashMap<>();
        Map<String, Long> exportedByExporter = new HashMap<>();
        Map<String, Double> queueSizeByExporter = new HashMap<>();
        Map<String, Double> queueCapacityByExporter = new HashMap<>();

        meterRegistry.forEachMeter(meter -> {
            if (meter instanceof Counter counter) {
                String meterName = counter.getId().getName();
                if (EXPORTED_COUNTER_NAME.equals(meterName)) {
                    long count = (long) counter.count();
                    totals.totalExported += count;
                    String destination = destinationOf(counter);
                    if (totals.anyDestination == null) {
                        totals.anyDestination = destination;
                    }
                    String exporter = counter.getId().getTag(EXPORTER_TAG);
                    if (exporter == null) {
                        if (counter.getId().getTag(DESTINATION_TAG) != null) {
                            totals.legacyExported += count;
                        }
                    } else if (!exporter.isEmpty()) {
                        names.add(exporter);
                        if (destination != null) {
                            destinations.putIfAbsent(exporter, capitalizeStorageType(destination));
                        }
                        exportedByExporter.merge(exporter, count, Long::sum);
                    }
                } else if (LOST_COUNTER_NAME.equals(meterName)) {
                    totals.totalLost += (long) counter.count();
                }
            } else if (meter instanceof Gauge gauge) {
                String meterName = gauge.getId().getName();
                if (QUEUE_SIZE_GAUGE_NAME.equals(meterName)) {
                    String exporter = gauge.getId().getTag(EXPORTER_TAG);
                    if (exporter != null && !exporter.isEmpty()) {
                        queueSizeByExporter.computeIfAbsent(exporter, _ -> gauge.value());
                    }
                } else if (QUEUE_CAPACITY_GAUGE_NAME.equals(meterName)) {
                    String exporter = gauge.getId().getTag(EXPORTER_TAG);
                    if (exporter != null && !exporter.isEmpty()) {
                        queueCapacityByExporter.computeIfAbsent(exporter, _ -> gauge.value());
                    }
                }
            }
        });

        String defaultStorageType = totals.anyDestination != null
                ? capitalizeStorageType(totals.anyDestination)
                : storageTypeFromConfiguration();
        return new MetricsSnapshot(
                totals.totalExported,
                totals.totalLost,
                totals.legacyExported,
                names,
                Map.copyOf(destinations),
                Map.copyOf(exportedByExporter),
                Map.copyOf(queueSizeByExporter),
                Map.copyOf(queueCapacityByExporter),
                defaultStorageType);
    }

    /** Тег назначения счётчика, или {@code null}, если его нет или он пуст. */
    private static @Nullable String destinationOf(Counter counter) {
        String destination = counter.getId().getTag(DESTINATION_TAG);
        return destination == null || destination.isEmpty() ? null : destination;
    }

    private ExporterStatusDto toIdleExporterStatus(MetricsSnapshot metrics, String exporterName) {
        // Порядок значим — см. toExporterStatus.
        double eventsPerSecond = calculateExporterRate(exporterName, metrics.exportedFor(exporterName));

        return row(exporterName, exporterName, metrics.storageFor(exporterName))
                .status(STATUS_IDLE)
                .queueFill(0.0)
                .eventsPerSecond(eventsPerSecond)
                .build();
    }

    /**
     * Строка экспортёра с живой сессией: выполняется, ждёт очереди или отказал, не выходя из цикла.
     *
     * @param snapshot    состояние менеджера на этот пересчёт
     * @param metrics     реестр метрик на этот пересчёт
     * @param exporterKey композитный ключ экспортёра
     * @param name        имя, уже разрешённое сборкой: повторное разрешение стоило бы ещё одного поиска
     * @param failure     отказ этого экспортёра, или {@code null}, если экспортёр не в отказе
     */
    private ExporterStatusDto toExporterStatus(ManagerSnapshot snapshot, MetricsSnapshot metrics,
                                               String exporterKey, String name,
                                               @Nullable ExporterFailure failure) {
        // Отказ сильнее и RUNNING, и WAITING: ключ отказавшего экспортёра остаётся среди активных
        // (цикл не выходит — он ждёт паузу повторной попытки и повторяет сессию), и без этой ветки
        // дашборд показывал бы зелёное «Активен» при нулевом потоке событий.
        String status = failure != null ? STATUS_ERROR
                : snapshot.runningKeys().contains(exporterKey) ? STATUS_RUNNING : STATUS_WAITING;

        // Строго до row(): calculateExporterRate заодно двигает lastExportTimes, из которого row()
        // берёт время последнего экспорта. Вызов после него дал бы пустое время до следующего
        // пересчёта — у экспортёра, который прямо сейчас пишет.
        double eventsPerSecond = calculateExporterRate(name, metrics.exportedFor(name));

        return row(exporterKey, name, resolveStorageTypeForExporter(snapshot, metrics, exporterKey, name))
                .status(status)
                .queueFill(metrics.queueFillFor(name))
                .eventsPerSecond(eventsPerSecond)
                .lastError(maskedReason(failure))
                .failureSince(failure != null ? failure.since() : null)
                .consecutiveFailures(failure != null ? failure.consecutiveFailures() : null)
                .build();
    }

    /** Причина без учётных данных: {@code /api/status} открыт роли USER (ADR-0004). */
    private static @Nullable String maskedReason(@Nullable ExporterFailure failure) {
        return failure == null ? null : failure.maskedReason();
    }

    /**
     * Хранилище экспортёра: собственный storageId, если менеджер его помнит, иначе — общий путь
     * разрешения по реестру метрик.
     *
     * @param snapshot     состояние менеджера на этот пересчёт
     * @param metrics      реестр метрик на этот пересчёт
     * @param exporterKey  композитный ключ экспортёра
     * @param exporterName имя информационной базы — под ним экспортёр известен реестру метрик
     */
    private String resolveStorageTypeForExporter(ManagerSnapshot snapshot, MetricsSnapshot metrics,
                                                 String exporterKey, String exporterName) {
        // Сначала storageId менеджера: он точен там, где одна информационная база пишет в несколько
        // хранилищ, — тег destination у такого экспортёра не один.
        String fromStorageIds = resolveFromExporterStorageIds(snapshot, exporterKey);
        return fromStorageIds != null ? fromStorageIds : metrics.storageFor(exporterName);
    }

    /**
     * Хранилище по storageId: из живой карты менеджера, а если её уже вычистили — из самого ключа.
     *
     * <p>Ключ — последний источник, переживающий выход цикла экспортёра: карту
     * {@link ExportersManager#exporterStorageIds} снимает {@link ExportersManager} вместе со всем
     * прочим состоянием ключа. Без него строка экспортёра, чьё хранилище удалили, доезжала бы до
     * конца общей цепочки и показывала глобально активное — то есть не то, которого у экспортёра
     * нет. Оговорка про композитный ключ существенна: у некомпозитного собственного хранилища и не
     * было, и тот же ответ, что у равнозначной активной строки, для него правильный.
     *
     * <p>Путь через ключ достаётся не только строке с вышедшим циклом: он берётся у любого ключа,
     * которого нет в живой карте, — например, у активного композитного ключа в окне между его
     * появлением и записью в карту. Расхождения это не даёт: менеджер кладёт в карту тот самый
     * storageId, из которого композитный ключ и собран, так что оба источника отвечают одинаково.
     *
     * <p>Удалённое хранилище дополнительно не помечается: текст причины рядом уже говорит, что его
     * не нашли, а «(удалено)» было бы выводом, который сервер делает за оператора и ошибётся, если
     * хранилище просто пересоздали с другим id.
     */
    private @Nullable String resolveFromExporterStorageIds(ManagerSnapshot snapshot, String exporterKey) {
        String storageId = snapshot.storageIds().get(exporterKey);
        if (storageId == null) {
            storageId = ExporterKey.storageId(exporterKey);
        }
        return storageId == null ? null : resolveStorageName(storageId);
    }

    private String resolveStorageName(String storageId) {
        return storageService
                .flatMap(svc -> svc.findById(storageId))
                .map(StorageDto::getName)
                .orElseGet(() -> capitalizeStorageType(extractTypeFromStorageId(storageId)));
    }

    private static String extractTypeFromStorageId(String storageId) {
        int dashIdx = storageId.lastIndexOf('-');
        if (dashIdx > 0 && HEX_SUFFIX.matcher(storageId.substring(dashIdx + 1)).matches()) {
            return storageId.substring(0, dashIdx);
        }
        return storageId;
    }

    /** Настроенное хранилище: динамическая конфигурация, иначе свойства приложения. */
    private String storageTypeFromConfiguration() {
        return activeStorageProvider
                .flatMap(ActiveStorageProvider::getActiveStorageConfig)
                .map(config -> capitalizeStorageType(config.type()))
                .orElse(configuredStorageType);
    }

    private double calculateTotalRate(long currentTotal) {
        long nowNanos = System.nanoTime();
        RateSnapshot previous = totalRateSnapshot.getAndSet(
                new RateSnapshot(currentTotal, nowNanos));

        long deltaCount = currentTotal - previous.count();
        long deltaNanos = nowNanos - previous.timestampNanos();
        if (deltaCount <= 0 || deltaNanos <= 0) {
            return 0.0;
        }
        return deltaCount * 1_000_000_000.0 / deltaNanos;
    }

    private double calculateExporterRate(String exporterName, long currentCount) {
        long nowNanos = System.nanoTime();
        RateSnapshot previous = rateSnapshots.put(exporterName,
                new RateSnapshot(currentCount, nowNanos));
        if (previous == null) {
            if (currentCount > 0) {
                lastExportTimes.put(exporterName, Instant.now());
            }
            return 0.0;
        }

        long deltaCount = currentCount - previous.count();
        long deltaNanos = nowNanos - previous.timestampNanos();
        if (deltaCount > 0) {
            lastExportTimes.put(exporterName, Instant.now());
        }
        if (deltaCount <= 0 || deltaNanos <= 0) {
            return 0.0;
        }
        return deltaCount * 1_000_000_000.0 / deltaNanos;
    }

    private String extractDatabaseName(String exporterKey) {
        int lastSep = exporterKey.lastIndexOf('/');
        if (lastSep < 0) lastSep = exporterKey.lastIndexOf('\\');
        return lastSep >= 0 ? exporterKey.substring(lastSep + 1) : exporterKey;
    }

    private static String resolveStorageTypeFromProperties(OnecLogProperties properties) {
        StorageType preferred = properties.getExporter().getPreferredStorage();
        if (preferred != null && isBackendEnabled(properties, preferred)) {
            return capitalizeStorageType(preferred.name());
        }
        if (properties.getClickhouse().isEnabled()) return "ClickHouse";
        if (properties.getElasticsearch().isEnabled()) return "Elasticsearch";
        if (properties.getOpensearch().isEnabled()) return "OpenSearch";
        if (properties.getLogstash().isEnabled()) return "Logstash";
        if (properties.getLoki().isEnabled()) return "Loki";
        if (properties.getAlloy().isEnabled()) return "Alloy";
        if (properties.getVictorialogs().isEnabled()) return "VictoriaLogs";
        if (properties.getFile().isEnabled()) return "File";
        return "None";
    }

    private static boolean isBackendEnabled(OnecLogProperties properties, StorageType storageType) {
        return switch (storageType) {
            case CLICKHOUSE -> properties.getClickhouse().isEnabled();
            case ELASTICSEARCH -> properties.getElasticsearch().isEnabled();
            case OPENSEARCH -> properties.getOpensearch().isEnabled();
            case LOGSTASH -> properties.getLogstash().isEnabled();
            case LOKI -> properties.getLoki().isEnabled();
            case ALLOY -> properties.getAlloy().isEnabled();
            case VICTORIALOGS -> properties.getVictorialogs().isEnabled();
            case FILE -> properties.getFile().isEnabled();
            case PENDING, NONE -> false;
        };
    }

    private static String capitalizeStorageType(String destination) {
        return switch (destination.toLowerCase(Locale.ROOT)) {
            case "clickhouse" -> "ClickHouse";
            case "elasticsearch" -> "Elasticsearch";
            case "opensearch" -> "OpenSearch";
            case "logstash" -> "Logstash";
            case "loki" -> "Loki";
            case "alloy" -> "Alloy";
            case "victorialogs" -> "VictoriaLogs";
            case "file" -> "File";
            case "fallback" -> "Fallback";
            default -> destination;
        };
    }

    private record RateSnapshot(long count, long timestampNanos) {}
}
