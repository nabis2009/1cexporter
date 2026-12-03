package com.onec.log.exporter.spill;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Подборщик осиротевших временных файлов ({@code spill-*.jsonl.tmp}) по всему дереву спилла
 * ({@code <база>/<бэкенд>/<буфер>/}), включая каталоги без живого экспортёра (#91, ADR-0020).
 *
 * <p>Удаляет <b>только</b> {@code .jsonl.tmp} старше {@link DiskSpillWriter#ORPHANED_TEMP_MIN_AGE_MILLIS}
 * (24 часа по метке времени в {@link SpillFileName}). Возраст защищает живые записи в полёте,
 * перезапускающиеся экспортёры и чужие процессы на общем томе без эвристик владения (ADR-0005).
 *
 * <p>Непроигранные {@code spill-*.jsonl}, каталог {@code quarantine/} и сами каталоги буферов не
 * трогаются намеренно (ADR-0020). Обход ограничен глубиной 2, не следует по симлинкам и изолирует
 * сбои листинга по-каталожно.
 */
public final class SpillTempFileSweeper implements AutoCloseable {

    /** Интервал периодического обхода дерева спилла (1 час). */
    public static final long DEFAULT_SWEEP_INTERVAL_SECONDS = 3_600L;

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final Path spillBaseDirectory;
    private final LongSupplier clock;
    private final DiskSpillWriter.DirectoryOpener directoryOpener;
    private final Logger logger;
    private final @Nullable ScheduledExecutorService scheduler;

    /**
     * Итог одного прохода подборщика.
     *
     * @param sweptFiles            число удалённых осиротевших {@code .jsonl.tmp}
     * @param freedBytes            освобождённый объём в байтах
     * @param unreadableDirectories число каталогов, которые не удалось перечислить во время прохода
     */
    public record SweepResult(int sweptFiles, long freedBytes, int unreadableDirectories) {
        static final SweepResult NONE = new SweepResult(0, 0L, 0);
    }

    /** Создаёт подборщик без фонового планировщика (для ручных проходов и тестов). */
    public SpillTempFileSweeper(Path spillBaseDirectory) {
        this(spillBaseDirectory, System::currentTimeMillis, Files::newDirectoryStream, null, false,
                TimeUnit.SECONDS.toMillis(DEFAULT_SWEEP_INTERVAL_SECONDS));
    }

    /**
     * Создаёт подборщик с фоновым планировщиком: первый проход сразу при старте, затем раз в
     * {@value #DEFAULT_SWEEP_INTERVAL_SECONDS} секунд.
     */
    public static SpillTempFileSweeper startScheduled(Path spillBaseDirectory) {
        return new SpillTempFileSweeper(spillBaseDirectory, System::currentTimeMillis,
                Files::newDirectoryStream, null, true,
                TimeUnit.SECONDS.toMillis(DEFAULT_SWEEP_INTERVAL_SECONDS));
    }

    SpillTempFileSweeper(Path spillBaseDirectory,
                         LongSupplier clock,
                         DiskSpillWriter.DirectoryOpener directoryOpener,
                         @Nullable Logger logger,
                         boolean startScheduler,
                         long sweepIntervalMillis) {
        this.spillBaseDirectory = Objects.requireNonNull(spillBaseDirectory, "spillBaseDirectory must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.directoryOpener = Objects.requireNonNull(directoryOpener, "directoryOpener must not be null");
        this.logger = logger != null ? logger : LoggerFactory.getLogger(SpillTempFileSweeper.class);

        if (startScheduler) {
            long interval = Math.max(1L, sweepIntervalMillis);
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "spill-orphan-temp-sweeper");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((thread, ex) ->
                        this.logger.error("Uncaught error on thread {}", thread.getName(), ex));
                return t;
            });
            this.scheduler.scheduleWithFixedDelay(this::sweepSafely, 0L, interval, TimeUnit.MILLISECONDS);
        } else {
            this.scheduler = null;
        }
    }

    /** Выполняет один обход дерева {@code <база>/<бэкенд>/<буфер>/} и удаляет просроченные {@code .tmp}. */
    public SweepResult sweep() {
        // Корень настроен оператором (может быть симлинком на примонтированный том, как и в
        // SpillBufferHealthIndicator); симлинки ВНУТРИ дерева не разворачиваются (NOFOLLOW_LINKS).
        if (!Files.isDirectory(spillBaseDirectory)) {
            return SweepResult.NONE;
        }
        long nowMillis = clock.getAsLong();
        long cutoffMillis = nowMillis - DiskSpillWriter.ORPHANED_TEMP_MIN_AGE_MILLIS;

        List<Path> destinationDirs;
        try {
            destinationDirs = listSubdirectories(spillBaseDirectory);
        } catch (IOException e) {
            logger.warn("Failed to list spill base directory {}: {}", spillBaseDirectory, e.getMessage());
            return new SweepResult(0, 0L, 1);
        }

        int swept = 0;
        long freedBytes = 0L;
        int unreadable = 0;
        long oldestSweptMillis = Long.MAX_VALUE;

        for (Path destinationDir : destinationDirs) {
            List<Path> bufferDirs;
            try {
                bufferDirs = listSubdirectories(destinationDir);
            } catch (IOException e) {
                unreadable++;
                logger.warn("Failed to list spill destination directory {}: {}", destinationDir, e.getMessage());
                continue;
            }
            for (Path bufferDir : bufferDirs) {
                BufferSweepOutcome outcome = sweepBufferDirectory(bufferDir, cutoffMillis);
                swept += outcome.sweptFiles();
                freedBytes += outcome.freedBytes();
                unreadable += outcome.unreadableDirectories();
                oldestSweptMillis = Math.min(oldestSweptMillis, outcome.oldestSweptMillis());
            }
        }

        if (swept > 0) {
            logger.info("Swept {} orphaned spill temp file(s) across {}: {} bytes freed, oldest {} h "
                            + "(ADR-0020; undelivered spill-*.jsonl files are left intact).",
                    swept, spillBaseDirectory, freedBytes,
                    TimeUnit.MILLISECONDS.toHours(Math.max(0L, nowMillis - oldestSweptMillis)));
        }
        return new SweepResult(swept, freedBytes, unreadable);
    }

    private BufferSweepOutcome sweepBufferDirectory(Path bufferDir, long cutoffMillis) {
        List<Path> tempFiles;
        try {
            tempFiles = listEntries(bufferDir, SpillFileName.TEMP_FILE_GLOB);
        } catch (IOException e) {
            logger.warn("Failed to list spill buffer directory {}: {}", bufferDir, e.getMessage());
            return new BufferSweepOutcome(0, 0L, 1, Long.MAX_VALUE);
        }

        int swept = 0;
        long freedBytes = 0L;
        long oldestSweptMillis = Long.MAX_VALUE;

        for (Path path : tempFiles) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Optional<SpillFileName> parsed = SpillFileName.parse(path);
            if (parsed.isEmpty() || !parsed.get().temp()) {
                continue;
            }
            long ts = parsed.get().timestampMillis();
            // ts <= 0 означает неизвестный возраст — не удаляем (ADR-0005).
            if (ts <= 0 || ts > cutoffMillis) {
                continue;
            }
            long size = safeFileSize(path);
            try {
                if (Files.deleteIfExists(path)) {
                    swept++;
                    freedBytes += size;
                    oldestSweptMillis = Math.min(oldestSweptMillis, ts);
                }
            } catch (IOException e) {
                logger.warn("Failed to sweep orphaned temp file {}: {}", path, e.getMessage());
            }
        }
        return new BufferSweepOutcome(swept, freedBytes, 0, oldestSweptMillis);
    }

    private void sweepSafely() {
        try {
            sweep();
        } catch (Exception e) {
            logger.warn("Spill orphan temp file sweep failed for {}: {}", spillBaseDirectory, e.getMessage());
        } catch (Error e) { // NOSONAR java:S1181 - scheduled task must survive Error instead of cancelling forever (#141)
            logger.error("Unexpected error during spill orphan temp file sweep for {}; scheduled sweeps will continue",
                    spillBaseDirectory, e);
        }
    }

    private List<Path> listSubdirectories(Path directory) throws IOException {
        List<Path> dirs = new ArrayList<>();
        for (Path entry : listEntries(directory, "*")) {
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                dirs.add(entry);
            }
        }
        return dirs;
    }

    private List<Path> listEntries(Path directory, String glob) throws IOException {
        try (DirectoryStream<Path> stream = directoryOpener.open(directory, glob)) {
            List<Path> entries = new ArrayList<>();
            for (Path entry : stream) {
                entries.add(entry);
            }
            return entries;
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException _) {
            return 0L;
        }
    }

    @Override
    public void close() {
        if (scheduler == null) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException _) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record BufferSweepOutcome(int sweptFiles, long freedBytes, int unreadableDirectories,
                                      long oldestSweptMillis) {}
}
