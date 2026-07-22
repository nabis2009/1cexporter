package com.onec.log.server.service;

import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import com.onec.log.manager.ExporterKey;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
    private static final String DESTINATION_TAG = "destination";
    private static final String EXPORTER_TAG = "exporter";
    private static final String STATUS_RUNNING = "RUNNING";
    private static final String STATUS_IDLE = "IDLE";
    private static final String STATUS_WAITING = "WAITING";
    private static final Pattern HEX_SUFFIX = Pattern.compile("[0-9a-f]+");

    private final Optional<ExportersManager> exportersManager;
    private final Optional<ActiveStorageProvider> activeStorageProvider;
    private final Optional<StorageService> storageService;
    private final MeterRegistry meterRegistry;
    private final String configuredStorageType;

    private final Map<String, RateSnapshot> rateSnapshots = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastExportTimes = new ConcurrentHashMap<>();
    private final AtomicReference<RateSnapshot> totalRateSnapshot =
            new AtomicReference<>(new RateSnapshot(0, System.nanoTime()));

    public ExportStatusService(Optional<ExportersManager> exportersManager,
                               Optional<ActiveStorageProvider> activeStorageProvider,
                               Optional<StorageService> storageService,
                               MeterRegistry meterRegistry,
                               OnecLogProperties properties) {
        this.exportersManager = Objects.requireNonNull(exportersManager);
        this.activeStorageProvider = Objects.requireNonNull(activeStorageProvider);
        this.storageService = Objects.requireNonNull(storageService);
        this.meterRegistry = Objects.requireNonNull(meterRegistry);
        this.configuredStorageType = resolveStorageTypeFromProperties(
                Objects.requireNonNull(properties));
    }

    public StatusDto getStatus() {
        Set<String> activeExporterKeys = exportersManager
                .map(ExportersManager::getActiveExporters)
                .orElse(Collections.emptySet());

        int runningCount = exportersManager
                .map(ExportersManager::getRunningExportersCount)
                .orElse(activeExporterKeys.size());
        int waitingCount = Math.max(0, activeExporterKeys.size() - runningCount);

        long totalExported = sumAllCounters(EXPORTED_COUNTER_NAME);
        long totalLost = sumAllCounters(LOST_COUNTER_NAME);
        double eventsPerSecond = calculateTotalRate(totalExported);

        Set<String> activeNames = activeExporterKeys.stream()
                .map(this::resolveExporterName)
                .collect(Collectors.toSet());

        List<ExporterStatusDto> exporters = new ArrayList<>(
                activeExporterKeys.stream()
                        .map(this::toExporterStatus)
                        .toList());

        Set<String> metricsExporterNames = discoverExporterNamesFromMetrics();
        for (String name : metricsExporterNames) {
            if (!activeNames.contains(name)) {
                exporters.add(toIdleExporterStatus(name));
            }
        }

        int totalCount = activeExporterKeys.size() + (int) metricsExporterNames.stream()
                .filter(n -> !activeNames.contains(n)).count();
        int idleCount = totalCount - activeExporterKeys.size();
        boolean isRunning = totalCount > 0;

        Set<String> allNames = new HashSet<>(activeNames);
        allNames.addAll(metricsExporterNames);
        rateSnapshots.keySet().retainAll(allNames);
        lastExportTimes.keySet().retainAll(allNames);

        return StatusDto.builder()
                .status(isRunning ? STATUS_RUNNING : STATUS_IDLE)
                .progress(isRunning ? -1.0 : 0.0)
                .processedEvents(totalExported)
                .eventsPerSecond(eventsPerSecond)
                .lostEvents(totalLost)
                .activeExporters(runningCount)
                .totalExporters(totalCount)
                .waitingExporters(waitingCount + idleCount)
                .lastError(null)
                .exporters(exporters)
                .build();
    }

    private String resolveExporterName(String exporterKey) {
        String name = exportersManager
                .map(m -> m.getExporterDatabaseNames().get(exporterKey))
                .orElse(null);
        if (name != null) {
            return name;
        }
        String path = ExporterKey.path(exporterKey);
        return extractDatabaseName(path);
    }

    private Set<String> discoverExporterNamesFromMetrics() {
        Set<String> names = new LinkedHashSet<>();
        for (Counter counter : meterRegistry.find(EXPORTED_COUNTER_NAME).counters()) {
            String name = counter.getId().getTag(EXPORTER_TAG);
            if (name != null && !name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    private ExporterStatusDto toIdleExporterStatus(String exporterName) {
        double eventsPerSecond = calculateExporterRate(exporterName);

        Instant lastTime = lastExportTimes.get(exporterName);
        String lastExportText = lastTime != null ? formatRelativeTime(lastTime) : "";

        String storageType = resolveStorageTypeFromMetrics(exporterName);

        return ExporterStatusDto.builder()
                .key(exporterName)
                .name(exporterName)
                .status(STATUS_IDLE)
                .queueFill(0.0)
                .eventsPerSecond(eventsPerSecond)
                .storage(storageType)
                .lastExport(lastExportText)
                .build();
    }

    private String resolveStorageTypeFromMetrics(String exporterName) {
        Collection<Counter> exporterCounters = meterRegistry.find(EXPORTED_COUNTER_NAME)
                .tag(EXPORTER_TAG, exporterName).counters();
        for (Counter counter : exporterCounters) {
            String destination = counter.getId().getTag(DESTINATION_TAG);
            if (destination != null && !destination.isEmpty()) {
                return capitalizeStorageType(destination);
            }
        }
        return resolveActiveStorageType();
    }

    private ExporterStatusDto toExporterStatus(String exporterKey) {
        String name = resolveExporterName(exporterKey);
        String storageType = resolveStorageTypeForExporter(name, exporterKey);

        double eventsPerSecond = calculateExporterRate(name);

        Instant lastTime = lastExportTimes.get(name);
        String lastExportText = lastTime != null ? formatRelativeTime(lastTime) : "";

        double queueFill = calculateQueueFill(name);

        String status = exportersManager
                .map(m -> m.getRunningExporterKeys().contains(exporterKey) ? STATUS_RUNNING : STATUS_WAITING)
                .orElse(STATUS_RUNNING);

        return ExporterStatusDto.builder()
                .key(exporterKey)
                .name(name)
                .status(status)
                .queueFill(queueFill)
                .eventsPerSecond(eventsPerSecond)
                .storage(storageType)
                .lastExport(lastExportText)
                .build();
    }

    /**
     * Resolves the storage type for a specific exporter from its metrics destination tag.
     * Falls back to the global active storage type if no exporter-specific counter exists.
     */
    private String resolveStorageTypeForExporter(String exporterName, String exporterKey) {
        // First try to resolve from ExportersManager storageIds (most accurate for multi-storage)
        String fromStorageIds = resolveFromExporterStorageIds(exporterKey);
        if (fromStorageIds != null) {
            return fromStorageIds;
        }

        Collection<Counter> exporterCounters = meterRegistry.find(EXPORTED_COUNTER_NAME)
                .tag(EXPORTER_TAG, exporterName).counters();
        for (Counter counter : exporterCounters) {
            String destination = counter.getId().getTag(DESTINATION_TAG);
            if (destination != null && !destination.isEmpty()) {
                return capitalizeStorageType(destination);
            }
        }
        return resolveActiveStorageType();
    }

    private String resolveFromExporterStorageIds(String exporterKey) {
        String storageId = exportersManager
                .map(m -> m.getExporterStorageIds().get(exporterKey))
                .orElse(null);
        if (storageId == null) {
            return null;
        }
        return resolveStorageName(storageId);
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

    /**
     * Resolves the active storage type from Micrometer metrics destination tag.
     * Falls back to the configured storage type from application properties.
     */
    private String resolveActiveStorageType() {
        Collection<Counter> counters = meterRegistry.find(EXPORTED_COUNTER_NAME).counters();
        for (Counter counter : counters) {
            String destination = counter.getId().getTag(DESTINATION_TAG);
            if (destination != null && !destination.isEmpty()) {
                return capitalizeStorageType(destination);
            }
        }

        Optional<DynamicStorageConfig> dynamicConfig = activeStorageProvider
                .flatMap(ActiveStorageProvider::getActiveStorageConfig);
        if (dynamicConfig.isPresent()) {
            return capitalizeStorageType(dynamicConfig.get().type());
        }

        return configuredStorageType;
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

    private double calculateExporterRate(String exporterName) {
        long currentCount = sumExporterCounters(exporterName);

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

    private long sumExporterCounters(String exporterName) {
        Collection<Counter> exporterCounters = meterRegistry.find(EXPORTED_COUNTER_NAME)
                .tag(EXPORTER_TAG, exporterName).counters();
        if (!exporterCounters.isEmpty()) {
            return sumCounterValues(exporterCounters);
        }
        return sumLegacyCounters();
    }

    private long sumLegacyCounters() {
        long total = 0;
        for (Counter counter : meterRegistry.find(EXPORTED_COUNTER_NAME).counters()) {
            if (counter.getId().getTag(EXPORTER_TAG) == null
                    && counter.getId().getTag(DESTINATION_TAG) != null) {
                total += (long) counter.count();
            }
        }
        return total;
    }

    private static long sumCounterValues(Collection<Counter> counters) {
        long total = 0;
        for (Counter counter : counters) {
            total += (long) counter.count();
        }
        return total;
    }

    private double calculateQueueFill(String exporterName) {
        double size = gaugeValue("onec.log.queue.size", EXPORTER_TAG, exporterName);
        double capacity = gaugeValue("onec.log.queue.capacity", EXPORTER_TAG, exporterName);
        if (capacity <= 0) return 0.0;
        return Math.min(1.0, size / capacity);
    }

    private double gaugeValue(String name, String tagKey, String tagValue) {
        Gauge gauge = meterRegistry.find(name).tag(tagKey, tagValue).gauge();
        return gauge != null ? gauge.value() : 0.0;
    }

    private long sumAllCounters(String counterName) {
        return sumCounterValues(meterRegistry.find(counterName).counters());
    }

    private String extractDatabaseName(String exporterKey) {
        int lastSep = exporterKey.lastIndexOf('/');
        if (lastSep < 0) lastSep = exporterKey.lastIndexOf('\\');
        return lastSep >= 0 ? exporterKey.substring(lastSep + 1) : exporterKey;
    }

    private static String resolveStorageTypeFromProperties(OnecLogProperties properties) {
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

    static String formatRelativeTime(Instant timestamp) {
        long seconds = Duration.between(timestamp, Instant.now()).toSeconds();
        if (seconds < 0) {
            seconds = 0;
        }
        if (seconds < 60) {
            return seconds + " сек назад";
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + " мин назад";
        }
        long hours = minutes / 60;
        if (hours < 24) {
            return hours + " ч назад";
        }
        long days = hours / 24;
        return days + " д назад";
    }

    private record RateSnapshot(long count, long timestampNanos) {}
}
