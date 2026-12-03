package com.onec.log.server.health;

import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Знаменатель {@code usagePercent} — самый полный буфер, а не сумма по всему дереву.
 *
 * <p>{@code max-size-mb} ограничивает ОДИН {@code DiskSpillWriter}, а после изоляции каталогов
 * (#53) у каждого экспортёра свой каталог, поэтому дерево законно содержит до N × max-size-mb при
 * полностью здоровых буферах. Деление суммы на потолок одного writer'а давало DOWN на здоровой
 * системе, а `/actuator/health` подпирает HEALTHCHECK контейнера — то есть рестарт ровно тогда,
 * когда буферы полны из-за аварии бэкенда.
 */
class SpillBufferHealthIndicatorTest {

    private static final int MAX_MB = 1;
    private static final long MAX_BYTES = MAX_MB * 1024L * 1024L;

    @TempDir
    Path base;

    private SpillBufferHealthIndicator indicator;

    @AfterEach
    void tearDown() {
        if (indicator != null) {
            indicator.destroy();
        }
    }

    private void buffer(String destination, String directory, double fillRatio) throws IOException {
        Path dir = base.resolve(destination).resolve(directory);
        Files.createDirectories(dir);
        Files.write(dir.resolve("spill-1000-1.jsonl"), new byte[(int) (MAX_BYTES * fillRatio)]);
    }

    private void orphanedTemp(String destination, String directory, double fillRatio) throws IOException {
        Path dir = base.resolve(destination).resolve(directory);
        Files.createDirectories(dir);
        Files.write(dir.resolve("spill-1000-1.jsonl.tmp"), new byte[(int) (MAX_BYTES * fillRatio)]);
    }

    /** Файлы раскладываются до конструктора: он планирует фоновое обновление с нулевой задержкой. */
    private Health health() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getSpill().setDirectory(base.toString());
        properties.getSpill().setMaxSizeMb(MAX_MB);
        indicator = new SpillBufferHealthIndicator(properties);
        indicator.refreshStats();
        return indicator.health();
    }

    @Test
    void healthIsUpWhenNoSingleBufferExceedsItsOwnCap() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.60);
        buffer("clickhouse", "db-f0e9d8c7b6a51423", 0.60);

        Health health = health();

        assertThat(health.getStatus())
                .describedAs("сумма даёт 120%% от потолка ОДНОГО writer'а, хотя оба буфера здоровы")
                .isEqualTo(Status.UP);
        assertThat((Double) health.getDetails().get("usagePercent")).isLessThan(100.0);
    }

    /**
     * Guard, зелёный до и после правки. Роняет его сравнение со СРЕДНИМ по каталогам: 50% дало бы UP.
     */
    @Test
    void healthIsDownWhenTheFullestBufferCrossesTheThreshold() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.95);
        buffer("clickhouse", "db-f0e9d8c7b6a51423", 0.05);

        assertThat(health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void healthDetailsReportTotalLargestAndBufferCount() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.60);
        buffer("loki", "db-f0e9d8c7b6a51423", 0.20);

        var details = health().getDetails();

        assertThat((Long) details.get("largestBufferBytes")).isEqualTo((long) (MAX_BYTES * 0.60));
        assertThat((Long) details.get("sizeBytes"))
                .describedAs("агрегат остаётся справочным: на него не смотрит ни один порог")
                .isEqualTo((long) (MAX_BYTES * 0.60) + (long) (MAX_BYTES * 0.20));
        assertThat((Integer) details.get("bufferCount")).isEqualTo(2);
        assertThat((Integer) details.get("pendingFiles")).isEqualTo(2);
    }

    // --- 2.9 (#56): осиротевшие .tmp видны в деталях, но не в пороге.

    /**
     * Страж против включения сирот в {@code usagePercent}. Порог DOWN означает «буфер вот-вот начнёт
     * терять события» и подпирает HEALTHCHECK контейнера; сироты потерь не вызывают, а рестарт их не
     * убирает — DOWN по ним был бы и ложным, и бесполезным (ADR-0005).
     */
    @Test
    void healthStaysUpWhenOrphanedTempFilesExceedTheThreshold() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.10);
        orphanedTemp("clickhouse", "db-a1b2c3d4e5f60718", 0.95);

        Health health = health();

        assertThat(health.getStatus())
                .describedAs("рестарт контейнера сирот не убирает — падать в DOWN из-за них бессмысленно")
                .isEqualTo(Status.UP);
        assertThat((Double) health.getDetails().get("usagePercent")).isLessThan(90.0);
    }

    @Test
    void healthDetailsReportTempFileBytesSeparately() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.10);
        orphanedTemp("clickhouse", "db-a1b2c3d4e5f60718", 0.25);

        var details = health().getDetails();

        assertThat((Long) details.get("tempFileBytes"))
                .describedAs("иначе место исчезает бесследно: du расходится с метриками без объяснения")
                .isEqualTo((long) (MAX_BYTES * 0.25));
        assertThat((Long) details.get("sizeBytes"))
                .describedAs("сироты — не данные, в объём буфера они не входят")
                .isEqualTo((long) (MAX_BYTES * 0.10));
        assertThat((Integer) details.get("pendingFiles"))
                .describedAs("и не файлы буфера: replay их не заберёт")
                .isEqualTo(1);
    }

    // --- #112: карантин виден в деталях, но не в пороге и не в объёме буфера.

    private void quarantined(String destination, String directory, double fillRatio) throws IOException {
        Path dir = base.resolve(destination).resolve(directory).resolve("quarantine");
        Files.createDirectories(dir);
        Files.write(dir.resolve("spill-1000-2.jsonl"), new byte[(int) (MAX_BYTES * fillRatio)]);
    }

    /**
     * Карантин вне бюджета (ADR-0008), а рестарт его не разбирает — только добавит копию. DOWN по нему
     * перезапускал бы контейнер без пользы.
     */
    @Test
    void healthStaysUpAndReportsQuarantineSeparately() throws IOException {
        buffer("clickhouse", "db-a1b2c3d4e5f60718", 0.10);
        quarantined("clickhouse", "db-a1b2c3d4e5f60718", 0.95);

        Health health = health();
        var details = health.getDetails();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat((Double) details.get("usagePercent")).isLessThan(90.0);
        assertThat((Integer) details.get("quarantineFiles")).isEqualTo(1);
        assertThat((Long) details.get("quarantineBytes")).isEqualTo((long) (MAX_BYTES * 0.95));
        assertThat((Integer) details.get("pendingFiles"))
                .describedAs("карантин replay не забирает — это не файлы буфера")
                .isEqualTo(1);
    }

    // --- #94: изоляция нечитаемых каталогов, устаревший снимок и счётчик сбоев обхода.

    private OnecLogProperties spillProperties() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getSpill().setDirectory(base.toString());
        properties.getSpill().setMaxSizeMb(MAX_MB);
        return properties;
    }

    private static List<Path> realList(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.toList();
        }
    }

    /** Mutable test clock so staleness checks run deterministically without sleeping. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    void unreadableBufferDirectoryDoesNotFreezeOtherBuffersAndReportsUnknown() throws IOException {
        buffer("clickhouse", "db-healthy", 0.30);
        buffer("clickhouse", "db-unreadable", 0.20);
        Path unreadableDir = base.resolve("clickhouse").resolve("db-unreadable");
        var meterRegistry = new SimpleMeterRegistry();
        var clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));

        indicator = new SpillBufferHealthIndicator(
                spillProperties(),
                meterRegistry,
                clock,
                dir -> {
                    if (dir.equals(unreadableDir)) {
                        throw new AccessDeniedException(dir.toString());
                    }
                    return realList(dir);
                },
                false,
                SpillBufferHealthIndicator.REFRESH_INTERVAL_SECONDS);

        indicator.refreshStats();
        Health health = indicator.health();
        var details = health.getDetails();

        assertThat(health.getStatus())
                .describedAs("нечитаемый буфер не должен выдавать UP, но и не должен валить HEALTHCHECK в DOWN")
                .isEqualTo(Status.UNKNOWN);
        assertThat((Integer) details.get("bufferCount")).isEqualTo(1);
        assertThat((Integer) details.get("pendingFiles")).isEqualTo(1);
        assertThat((Long) details.get("sizeBytes")).isEqualTo((long) (MAX_BYTES * 0.30));
        assertThat((Integer) details.get("unreadableDirectories")).isEqualTo(1);
        assertThat((Long) details.get("scanFailures")).isEqualTo(1L);
        assertThat((Boolean) details.get("stale")).isFalse();
        assertThat(meterRegistry.get(SpillBufferHealthIndicator.SCAN_FAILURES_METRIC).counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void downStillWinsOverUnreadableDirectoryWhenReadableBufferIsFull() throws IOException {
        buffer("clickhouse", "db-full", 0.95);
        buffer("clickhouse", "db-unreadable", 0.10);
        Path unreadableDir = base.resolve("clickhouse").resolve("db-unreadable");

        indicator = new SpillBufferHealthIndicator(
                spillProperties(),
                null,
                new MutableClock(Instant.parse("2026-12-01T10:00:00Z")),
                dir -> {
                    if (dir.equals(unreadableDir)) {
                        throw new AccessDeniedException(dir.toString());
                    }
                    return realList(dir);
                },
                false,
                SpillBufferHealthIndicator.REFRESH_INTERVAL_SECONDS);

        indicator.refreshStats();
        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat((Integer) health.getDetails().get("unreadableDirectories")).isEqualTo(1);
    }

    @Test
    void unreadableQuarantineDirectoryDoesNotDropHealthyBufferStats() throws IOException {
        buffer("clickhouse", "db-one", 0.40);
        quarantined("clickhouse", "db-one", 0.10);
        Path quarantineDir = base.resolve("clickhouse").resolve("db-one").resolve("quarantine");

        indicator = new SpillBufferHealthIndicator(
                spillProperties(),
                null,
                new MutableClock(Instant.parse("2026-12-01T10:00:00Z")),
                dir -> {
                    if (dir.equals(quarantineDir)) {
                        throw new AccessDeniedException(dir.toString());
                    }
                    return realList(dir);
                },
                false,
                SpillBufferHealthIndicator.REFRESH_INTERVAL_SECONDS);

        indicator.refreshStats();
        Health health = indicator.health();
        var details = health.getDetails();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat((Integer) details.get("bufferCount")).isEqualTo(1);
        assertThat((Long) details.get("sizeBytes")).isEqualTo((long) (MAX_BYTES * 0.40));
        assertThat((Integer) details.get("unreadableDirectories")).isEqualTo(1);
    }

    @Test
    void staleSnapshotTransitionsFromUpToUnknown() throws IOException {
        buffer("clickhouse", "db-healthy", 0.20);
        var clock = new MutableClock(Instant.parse("2026-12-01T10:00:00Z"));
        var meterRegistry = new SimpleMeterRegistry();
        var failBase = new java.util.concurrent.atomic.AtomicBoolean(false);

        indicator = new SpillBufferHealthIndicator(
                spillProperties(),
                meterRegistry,
                clock,
                dir -> {
                    if (failBase.get() && dir.equals(base)) {
                        throw new AccessDeniedException(dir.toString());
                    }
                    return realList(dir);
                },
                false,
                SpillBufferHealthIndicator.REFRESH_INTERVAL_SECONDS);

        // До первого обновления снимок не подтверждён -> UNKNOWN.
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat((Boolean) indicator.health().getDetails().get("stale")).isTrue();

        indicator.refreshStats();
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat((Boolean) indicator.health().getDetails().get("stale")).isFalse();

        // Базовый каталог перестаёт читаться; через STALE_THRESHOLD_SECONDS + 1 статус уходит из UP в UNKNOWN.
        failBase.set(true);
        clock.advance(Duration.ofSeconds(SpillBufferHealthIndicator.STALE_THRESHOLD_SECONDS + 1));
        indicator.refreshStats();

        Health staleHealth = indicator.health();
        assertThat(staleHealth.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat((Boolean) staleHealth.getDetails().get("stale")).isTrue();
        assertThat((Long) staleHealth.getDetails().get("scanFailures")).isEqualTo(1L);
        assertThat(meterRegistry.get(SpillBufferHealthIndicator.SCAN_FAILURES_METRIC).counter().count())
                .isEqualTo(1.0);
    }

    // --- #141: Error в теле refreshStats не отменяет расписание навсегда.

    @Test
    void scheduledRefreshSurvivesErrorAndRecoversOnNextTick() throws Exception {
        buffer("clickhouse", "db-healthy", 0.25);
        var calls = new AtomicInteger();
        var recovered = new CountDownLatch(1);

        indicator = new SpillBufferHealthIndicator(
                spillProperties(),
                null,
                Clock.systemUTC(),
                dir -> {
                    if (dir.equals(base) && calls.incrementAndGet() == 1) {
                        throw new AssertionError("synthetic Error on first refresh");
                    }
                    List<Path> listed = realList(dir);
                    if (dir.equals(base) && calls.get() >= 2) {
                        recovered.countDown();
                    }
                    return listed;
                },
                true,
                1L);

        assertThat(recovered.await(10, TimeUnit.SECONDS))
                .describedAs("после Error на первом тике планировщик обязан продолжать refreshStats")
                .isTrue();
        // Дождаться, пока refreshStats завершит присваивание cachedStats/lastUpdate.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (indicator.health().getStatus() != Status.UP && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat((Long) indicator.health().getDetails().get("scanFailures")).isGreaterThanOrEqualTo(1L);
    }
}
