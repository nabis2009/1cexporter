package com.onec.log.manager;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.manager.reader.EventLogReaderAdapter;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.ExportContext;
import com.onec.log.core.PoisonPositions;
import com.onec.log.core.WorkAdmission;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import com.onec.log.exporter.EventLogExporter;
import com.onec.log.exporter.MdcContextManager;
import com.onec.log.exporter.StorageDestinationResolver;
import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.parser.reader.ParserMetrics;

import java.io.File;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.util.Collection;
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
import java.util.stream.Collectors;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

public class ExportersManager implements SmartLifecycle, AutoCloseable {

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
    private final Map<String, WatcherBinding> taggedWatchers = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> runExporters = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> sessionTokens = new ConcurrentHashMap<>();
    private final Map<String, String> exporterDatabaseNames = new ConcurrentHashMap<>();
    private final Map<String, String> exporterStorageIds = new ConcurrentHashMap<>();
    private final Set<String> runningExporterKeys = ConcurrentHashMap.newKeySet();
    private final Set<String> activeStorageBindings = ConcurrentHashMap.newKeySet();
    private final Map<String, Set<String>> compositeKeyToBindings = new ConcurrentHashMap<>();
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
    // Per-exporter (compositeKey) set of poison positions the converter must skip.
    private final Map<String, Set<PoisonKey>> poisonPositionsByExporter = new ConcurrentHashMap<>();
    // Per-exporter (compositeKey) consecutive-failure counter, keyed by position. Lives here (not in
    // the converter/reader) so it survives session restarts. Mutated only on the exporter's own thread.
    private final Map<String, PositionFailure> timeoutFailuresByExporter = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ReentrantLock watcherLock = new ReentrantLock();
    private final ReentrantLock enabledLock = new ReentrantLock();
    private final Condition enabledCondition = enabledLock.newCondition();
    private final AtomicReference<@Nullable ExecutorService> executorService = new AtomicReference<>();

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

    private void checkSettings() {
        if (configuration.getWritingMaxDop() <= 0)
            throw new ConfigurationException("WritingMaxDegreeOfParallelism cannot be <= 0");
        if (configuration.getCollectedFactor() <= 0)
            throw new ConfigurationException("CollectedFactor cannot be <= 0");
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
                ClstWatcher watcher = new ClstWatcher(clstFolder.getFolder(), clstFolder.getTemplates());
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

        sessionTokens.values().forEach(st -> st.set(true));

        runExporters.values().forEach(cts -> cts.set(true));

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

        for (WatcherBinding binding : clstWatchers) {
            closeWatcherSafely(binding.watcher());
        }
        clstWatchers.clear();
        taggedWatchers.clear();
        runExporters.clear();
        sessionTokens.clear();
        exporterDatabaseNames.clear();
        exporterStorageIds.clear();
        runningExporterKeys.clear();
        activeStorageBindings.clear();
        compositeKeyToBindings.clear();
        pathAdmissions.clear();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    public int getActiveExportersCount() {
        return runExporters.size();
    }

    /**
     * Каталоги кластеров, наблюдение за которыми потеряно окончательно.
     *
     * <p>Экспортёры при этом продолжают работать — перестаёт подхватываться только добавление и
     * удаление информационных баз в {@code 1CV8Clst.lst}. Предназначено для health-детали:
     * менять статус на DOWN по этому признаку нельзя, {@code /actuator/health} опрашивается
     * анонимным Docker HEALTHCHECK, и транзиентный сбой WatchService начал бы перезапускать
     * контейнер.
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

    public int getRunningExportersCount() {
        return runningExporterKeys.size();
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
        return Set.copyOf(runningExporterKeys);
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
            ClstWatcher watcher = new ClstWatcher(clstFolder.getFolder(), clstFolder.getTemplates());
            WatcherBinding binding = new WatcherBinding(watcher, storageIds);
            started = wireWatcher(binding);
            clstWatchers.add(binding);
            if (tag != null) {
                taggedWatchers.put(tag, binding);
            }
        } catch (ConfigurationException e) {
            // Остаётся только ради типа: не заворачивать своё исключение в своё.
            // К закрытию ресурсов эта ветка отношения больше не имеет.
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
        keysToStop.retainAll(runExporters.keySet());

        int stopped = 0;
        for (String key : keysToStop) {
            if (stopSingleExporter(key)) {
                stopped++;
            }
        }
        return stopped;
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
        if (!running.get()) {
            throw new IllegalStateException("ExportersManager is not running");
        }
        return startExporter(path, dataBaseName, dataBaseName, storageIds) > 0;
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
     * @param exporterKey the exporter key (composite key or plain path) to stop
     * @return true if at least one exporter was found and stopped
     */
    public boolean stopExporterByKey(String exporterKey) {
        watcherLock.lock();
        try {
            if (ExporterKey.isComposite(exporterKey)) {
                return stopSingleExporter(exporterKey);
            }
            List<String> keysToStop = runExporters.keySet().stream()
                    .filter(key -> ExporterKey.path(key).equals(exporterKey))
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
        boolean removed = ExporterKey.isComposite(key)
                ? suppressedKeys.remove(key)
                : suppressedKeys.removeIf(suppressed -> ExporterKey.path(suppressed).equals(key));
        if (removed) {
            logger.info("Exporter start suppression lifted for key: {}", key);
        }
        return removed;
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
        exporterStorageIds.remove(compositeKey);
        poisonPositionsByExporter.remove(compositeKey);
        timeoutFailuresByExporter.remove(compositeKey);
        releaseBindings(compositeKey);
        if (cts == null) {
            return false;
        }
        AtomicBoolean st = sessionTokens.remove(compositeKey);
        if (st != null) {
            st.set(true);
        }
        cts.set(true);
        unregisterExporterMetrics(databaseName);
        logger.info("Exporter stopped by key: {}", compositeKey);
        recordExporterStopped();
        return true;
    }

    private void unregisterExporterMetrics(@Nullable String databaseName) {
        if (databaseName == null) {
            return;
        }
        ExportMetrics exportMetricsValue = exportMetrics.get();
        if (exportMetricsValue != null) {
            exportMetricsValue.unregisterExporter(databaseName);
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
        File logFolder = Paths.get(path, "1Cv8Log").toFile();
        File lgfFile = new File(logFolder, "1Cv8.lgf");

        if (!lgfFile.exists()) {
            logger.info("Event log of \"{}\" is in \"new\" format, it won't be handled", name);
            return 0;
        }

        if (!running.get()) {
            return 0;
        }

        if (storageIds == null || storageIds.isEmpty()) {
            return startSingleExporter(path, name, dataBaseName, null, logFolder) ? 1 : 0;
        }

        int started = 0;
        for (String storageId : storageIds) {
            if (startSingleExporter(path, name, dataBaseName, storageId, logFolder)) {
                started++;
            }
        }
        return started;
    }

    private boolean startSingleExporter(String path, String name, String dataBaseName,
                                         @Nullable String storageId, File logFolder) {
        String compositeKey = new ExporterKey(path, storageId).toKey();

        // Подавление проверяется здесь, потому что это единственная точка, через которую проходят
        // все пути подъёма: ревайвал, автостарт, обработчики состава watcher'а и прямое добавление.
        // Проверка в каждом из них по отдельности разъехалась бы при добавлении следующего.
        if (isSuppressed(compositeKey)) {
            logger.debug("Not starting exporter {}: explicitly stopped by an operator", compositeKey);
            return false;
        }

        // Идемпотентность проверяем ДО acquireBinding. Иначе ревайв (ExporterRevivalScheduler зовёт
        // reviveExporters раз в минуту и безусловно прогоняет startExporter по всем инфобазам,
        // включая уже работающие) упирается в занятый самим же экспортёром ключ storageId:dataBaseName
        // и пишет WARN о конфликте на каждый живой экспортёр. Результат тот же, что дал бы putIfAbsent
        // ниже, — false и нетронутое состояние; настоящие конфликты (другой compositeKey на ту же
        // пару storage+БД) по-прежнему предупреждаются.
        if (runExporters.containsKey(compositeKey)) {
            return false;
        }

        String bindingKey = acquireBinding(storageId, dataBaseName);
        if (bindingKey == null) {
            return false;
        }

        AtomicBoolean cancellationToken = new AtomicBoolean(false);
        AtomicBoolean existing = runExporters.putIfAbsent(compositeKey, cancellationToken);
        if (existing != null) {
            releaseBindingKey(bindingKey);
            return false;
        }

        try {
            ExecutorService es = this.executorService.get();
            if (es == null) {
                runExporters.remove(compositeKey, cancellationToken);
                releaseBindingKey(bindingKey);
                logger.warn("Cannot start exporter for {}: executor not initialized", compositeKey);
                return false;
            }
            exporterDatabaseNames.put(compositeKey, dataBaseName);
            if (storageId != null) {
                exporterStorageIds.put(compositeKey, storageId);
            }
            if (!bindingKey.isEmpty()) {
                compositeKeyToBindings.put(compositeKey, Set.of(bindingKey));
            }
            // Future намеренно не сохраняется — ждать завершения экспортёра здесь некому, — но и
            // молча его терять нельзя: без catch любой отказ на бутстрапе (registerPath, MDC,
            // создание сессии) исчезает внутри Future, и экспортёр просто «не работает» без следа
            // в логе. Ошибки самой сессии сюда не доходят, их разбирает runSessionWithErrorHandling.
            es.submit(() -> {
                try {
                    runExporterLoop(compositeKey, dataBaseName, logFolder, cancellationToken, storageId);
                } catch (Exception e) {
                    logger.error("Exporter task for {} terminated unexpectedly", compositeKey, e);
                    recordExporterError();
                }
            });
            logger.info("Event log exporter for \"{}\" to \"{}\" is started (storageId: {})", name, dataBaseName, storageId);
            recordExporterStarted();
            return true;
        } catch (Exception e) {
            runExporters.remove(compositeKey, cancellationToken);
            exporterDatabaseNames.remove(compositeKey);
            exporterStorageIds.remove(compositeKey);
            compositeKeyToBindings.remove(compositeKey);
            releaseBindingKey(bindingKey);
            if (e instanceof RejectedExecutionException) {
                logger.warn("Cannot start exporter for {}: executor is shut down", compositeKey);
                return false;
            }
            throw e;
        }
    }

    /**
     * Attempts to acquire a storage binding for conflict detection.
     *
     * @return the acquired binding key, empty string if no binding needed, or null if conflict detected
     */
    private @Nullable String acquireBinding(@Nullable String storageId, String dataBaseName) {
        if (storageId == null) {
            return "";
        }
        String key = storageId + ":" + dataBaseName;
        if (!activeStorageBindings.add(key)) {
            logger.warn("Conflict: database '{}' is already being exported to storage '{}'", dataBaseName, storageId);
            return null;
        }
        return key;
    }

    private void releaseBindingKey(String bindingKey) {
        if (!bindingKey.isEmpty()) {
            activeStorageBindings.remove(bindingKey);
        }
    }

    private void releaseBindings(String compositeKey) {
        Set<String> bindings = compositeKeyToBindings.remove(compositeKey);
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

        runningExporterKeys.add(compositeKey);

        String exporterId = UUID.randomUUID().toString().substring(0, 8);
        ExportContext baseContext = new ExportContext(
                exporterId, dataBaseName, null, StorageType.PENDING);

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
                    sleepBeforeRetry(shutdownToken);
                }
            }
        } finally {
            runningExporterKeys.remove(compositeKey);
            deregisterPath(path);
            releaseOwnership(compositeKey, shutdownToken);
        }
    }

    private boolean runSessionWithErrorHandling(String compositeKey, String dataBaseName, File logFolder,
                                                AtomicBoolean shutdownToken, ExportContext baseContext,
                                                @Nullable String storageId, PathAdmission pathAdmission) {
        var sessionToken = new AtomicBoolean(false);
        sessionTokens.put(compositeKey, sessionToken);
        boolean sessionCancelled;
        try {
            String path = ExporterKey.path(compositeKey);
            String storageQualifier = new ExporterKey(path, storageId).storageQualifier();
            PoisonPositions sessionPoison = (fileName, endPosition) -> isPoison(compositeKey, fileName, endPosition);
            executeExporterSession(dataBaseName, logFolder, sessionToken, baseContext, storageId,
                    storageQualifier, sessionPoison, pathAdmission);
        } catch (CancellationException _) {
            shutdownToken.set(true);
        } catch (ConfigurationException e) {
            logger.error("Configuration error for exporter {}: {}", dataBaseName, e.getMessage());
            shutdownToken.set(true);
            recordExporterError();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("EventLogExporter interrupted", e);
        } catch (Exception ex) {
            ReferenceResolutionTimeoutException timeout = findReferenceTimeout(ex);
            if (timeout != null) {
                // A reference-resolution timeout is a handled, recovering condition (it drives a
                // session restart and, past MAX_POISON_RESTARTS, a poison-skip). It is already
                // observable via onec.log.converter.reference.timeout and .poison.skipped, so it is
                // NOT counted as a hard exporter error — that counter is for real/unexpected failures.
                handleReferenceTimeout(compositeKey, dataBaseName, timeout);
            } else {
                logger.error("Failed to execute EventLogExporter for database: {}", dataBaseName, ex);
                recordExporterError();
            }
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

    /** Unwraps the cause chain looking for a reference-resolution timeout (wrapped by EventLogExporter). */
    private static @Nullable ReferenceResolutionTimeoutException findReferenceTimeout(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof ReferenceResolutionTimeoutException timeout) {
                return timeout;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    /**
     * Counts consecutive resolution timeouts at the same event position for this exporter. After
     * {@link #MAX_POISON_RESTARTS} restarts on the same position the event is marked poison; the
     * next session's converter then skips it (deliberate single-event loss), which advances the
     * cursor past it and breaks the restart livelock. Runs on the exporter's own thread.
     */
    // Package-private for testing the escape decision directly.
    void handleReferenceTimeout(String compositeKey, String dataBaseName,
                                ReferenceResolutionTimeoutException timeout) {
        String fileName = timeout.getFileName();
        long endPosition = timeout.getEndPosition();
        PositionFailure updated = timeoutFailuresByExporter.compute(compositeKey, (_, prev) -> {
            if (prev != null && prev.fileName().equals(fileName) && prev.endPosition() == endPosition) {
                return new PositionFailure(fileName, endPosition, prev.count() + 1);
            }
            return new PositionFailure(fileName, endPosition, 1);
        });

        if (updated.count() >= MAX_POISON_RESTARTS) {
            poisonPositionsByExporter
                    .computeIfAbsent(compositeKey, _ -> ConcurrentHashMap.newKeySet())
                    .add(new PoisonKey(fileName, endPosition));
            timeoutFailuresByExporter.remove(compositeKey);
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

    private void releaseOwnership(String compositeKey, AtomicBoolean shutdownToken) {
        if (runExporters.remove(compositeKey, shutdownToken)) {
            sessionTokens.remove(compositeKey);
            exporterDatabaseNames.remove(compositeKey);
            exporterStorageIds.remove(compositeKey);
            poisonPositionsByExporter.remove(compositeKey);
            timeoutFailuresByExporter.remove(compositeKey);
            releaseBindings(compositeKey);
        }
    }

    private void executeExporterSession(String dataBaseName, File logFolder,
                                        AtomicBoolean cancellationToken, ExportContext baseContext,
                                        @Nullable String storageId,
                                        @Nullable String storageQualifier,
                                        PoisonPositions poisonPositions,
                                        PathAdmission pathAdmission) throws InterruptedException {
        runExporter(getStorage(dataBaseName, storageId, storageQualifier),
                dataBaseName, logFolder, cancellationToken, baseContext, poisonPositions, pathAdmission);
    }

    private void runExporter(EventLogWriter storage, String dataBaseName, File logFolder,
                             AtomicBoolean cancellationToken, ExportContext baseContext,
                             PoisonPositions poisonPositions, PathAdmission pathAdmission) throws InterruptedException {
        // Владение storage переходит к экспортёру при успешном создании: его закроет
        // EventLogExporter.close(). Закрывать storage здесь нельзя — при исчерпании
        // бюджета shutdown close() возвращает управление, пока поток-закрыватель ещё
        // жив, и второй close() вошёл бы в writer параллельно первому.
        try (EventLogExporter exporter = createExporter(storage, dataBaseName, logFolder, baseContext, poisonPositions)) {
            exporter.setObservationRegistry(observationRegistry.get());
            exporter.setWorkAdmission(new PerPathWorkAdmission(pathAdmission));
            exporter.start(cancellationToken);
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
     * <p>{@code catch (RuntimeException)} достаточно: ни подготовка настроек, ни
     * резолв типа хранилища, ни конструктор экспортёра checked-исключений не объявляют.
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
            com.onec.log.core.EventLogReaderFactory readerFactory =
                    (s, p) -> new EventLogReaderAdapter(s, p, converter, pm, cm, mapper);

            String resolvedStorageType = StorageDestinationResolver.resolve(storage);
            MdcContextManager.setStorageType(resolvedStorageType);

            StorageType storageType = resolveStorageType(resolvedStorageType);
            ExportContext sessionContext = new ExportContext(
                    baseContext.exporterId(), dataBaseName, null, storageType);

            Logger exporterLogger = LoggerFactory.getLogger(EventLogExporter.class);
            return new EventLogExporter(settings, storage,
                    storage instanceof com.onec.log.core.EventLogPositionReader positionReader ? positionReader : null,
                    readerFactory, exporterLogger, exportMetrics.get(), sessionContext);
        } catch (RuntimeException e) {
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

    private void sleepBeforeRetry(AtomicBoolean shutdownToken) {
        try {
            long remainingMs = TimeUnit.SECONDS.toMillis(configuration.getRestartDelaySec());
            while (remainingMs > 0 && !shutdownToken.get() && !Thread.currentThread().isInterrupted()) {
                long sleepMs = Math.min(remainingMs, SLEEP_CHECK_INTERVAL_MS);
                Thread.sleep(sleepMs);
                remainingMs -= sleepMs;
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
            logger.info("Configuration reload: {} active session(s) will restart with new settings", cancelled);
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

    private void recordExporterError() {
        ManagerMetrics m = this.metrics.get();
        if (m != null) {
            m.recordExporterError();
        }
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
