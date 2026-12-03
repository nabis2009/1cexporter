package com.onec.log.manager;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.core.StorageType;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.NoOpEventLogWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Пауза повторной попытки (#87): растёт удвоением от {@code restart-delay-sec} до
 * {@code max-restart-delay-sec}, её соблюдают и цикл экспортёра, и {@code startSingleExporter},
 * явный старт оператором снимает её вместе с серией, а лог перестаёт повторять одно и то же.
 * Строка повтора срабатывает и у отказа внутри {@code start()}, потому что причина держится, пока
 * сессия не дошла до работы (#110).
 *
 * <p>Время двигает тест ({@link ManualClock}). Перед сдвигом часов тест дожидается, пока цикл заснёт
 * ({@link #awaitLoopAsleep}): иначе цикл прочёл бы начало сна уже после сдвига и ждал бы на один
 * сдвиг дольше. Ждёт по чтениям часов, а не по времени: под нагрузкой сборки фиксированной паузы
 * не хватило.
 */
class ExporterRetryPauseTest {

    @TempDir
    Path tempDir;

    private final Configuration configuration = new Configuration();
    private final ManualClock clock = new ManualClock();

    @BeforeEach
    void setUp() {
        configuration.setEnabled(true);
        configuration.setClstFolders(Collections.emptyList());
        configuration.setStorageType(StorageType.CLICKHOUSE);
        configuration.setClickHouseConnectionString("jdbc:clickhouse://localhost:8123");
    }

    // ── startSingleExporter: экспортёр, чей цикл вышел ─────────────────────────────────────────

    /**
     * Мутация 1: без проверки паузы в {@code startSingleExporter} первый же повторный подъём
     * проходит — отказ разрешения конфигурации повторялся бы с каждым тиком ревайвала.
     */
    @Test
    void exporterWhoseLoopExited_isNotStartedBeforeItsRetryPauseEnds() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, 1)));

            assertFalse(manager.addDirectExporter(infoBase, "DB1", "S1"),
                    "до конца паузы повторной попытки экспортёр не поднимается");
            clock.advance(Duration.ofSeconds(4));
            assertFalse(manager.addDirectExporter(infoBase, "DB1", "S1"),
                    "первая пауза — restart-delay-sec, 5 с по умолчанию");
            clock.advance(Duration.ofSeconds(1));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"),
                    "по окончании паузы экспортёр поднимается");
        }
    }

    /** Пауза после n-й неуспешной попытки подряд: 1, 2, 4 и дальше не больше потолка. */
    @Test
    void retryPause_doublesWithEachConsecutiveFailureUpToTheCeiling() throws IOException {
        configuration.setRestartDelaySec(1);
        configuration.setMaxRestartDelaySec(4);
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        long[] expectedPauseSec = {1, 2, 4, 4};

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            for (int attempt = 1; attempt <= expectedPauseSec.length; attempt++) {
                int expectedAttempts = attempt;
                assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, expectedAttempts)));

                Duration pause = Duration.ofSeconds(expectedPauseSec[attempt - 1]);
                clock.advance(pause.minusMillis(1));
                assertFalse(manager.addDirectExporter(infoBase, "DB1", "S1"),
                        "после попытки " + attempt + " пауза " + pause + " ещё не кончилась");
                clock.advance(Duration.ofMillis(1));
                assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"),
                        "после попытки " + attempt + " пауза " + pause + " кончилась");
            }
        }
    }

    // ── Цикл экспортёра: отказ конструктора хранилища цикл не выводит ──────────────────────────

    /**
     * Мутация 2: цикл, спящий {@code restart-delay-sec} вместо паузы, повторяет сессию раньше.
     * Главный симптом спеки #82 — отказ конструктора хранилища — идёт именно этим путём, мимо
     * {@code startSingleExporter}.
     */
    @Test
    void loopRetry_waitsForTheRetryPauseRatherThanTheRestartDelay() throws IOException {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib");
        AtomicInteger attempts = new AtomicInteger();

        try (ExportersManager manager = startedManager(constructorFailing(attempts))) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            reachThirdAttempt(attempts);

            // Пауза после третьей попытки — 4 с. restart-delay-sec (1 с) от начала сна прошёл
            // дважды, а цикл обязан ждать дальше.
            clock.advance(Duration.ofSeconds(2));
            assertTrue(staysTrue(() -> attempts.get() == 3),
                    "повтор внутри цикла ждёт паузу повторной попытки, а не restart-delay-sec");

            clock.advance(Duration.ofSeconds(2));
            assertTrue(awaitCondition(() -> attempts.get() == 4), "по окончании паузы цикл повторяет сессию");
        }
    }

    /**
     * AC5: успешная сессия — вернувшаяся без исключения — сбрасывает и причину, и серию, и
     * следующий отказ начинается с базовой паузы. Здоровая сессия сама не возвращается, поэтому её
     * возвращает отмена сессий, как при сохранении {@code config.json}.
     *
     * <p>Краснеет, если на возврате сессии снимать только причину, а серию оставлять: третья
     * попытка продолжила бы серию из двух, и пауза после неё была бы 4 с, а не 1.
     */
    @Test
    void successfulSession_resetsTheSeries_soTheNextFailureStartsFromTheBasePause()
            throws IOException {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        AtomicInteger attempts = new AtomicInteger();
        AtomicBoolean broken = new AtomicBoolean(true);
        StorageFactory factory = _ -> {
            if (broken.get()) {
                attempts.incrementAndGet();
                throw new IllegalArgumentException("storage is misconfigured");
            }
            return new NoOpEventLogWriter();
        };

        try (ExportersManager manager = startedManager(factory)) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> attempts.get() == 1));
            awaitLoopAsleep();
            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> attempts.get() == 2));
            awaitLoopAsleep();

            broken.set(false);
            clock.advance(Duration.ofSeconds(2));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().isEmpty()),
                    "сессия дошла до работы — причина снята");

            broken.set(true);
            manager.applyConfigurationChanges();
            assertTrue(awaitCondition(() -> {
                ExporterFailure failure = manager.getExporterFailures().get(key);
                return failure != null && failure.consecutiveFailures() == 1;
            }), "успешная сессия сбрасывает серию — следующий отказ первый в новой");
            assertEquals(3, attempts.get());
            awaitLoopAsleep();

            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> attempts.get() == 4),
                    "следующий сбой начинается с базовой паузы, а не с продолжения удвоения");
        }
    }

    // ── Явный старт оператором ─────────────────────────────────────────────────────────────────

    /**
     * Мутация 3 для вышедшего цикла: без снятия паузы явный старт ничего бы не поднял до её конца.
     * Заодно — что причина остаётся на экране до исхода повтора, а следующий отказ начинает новую
     * серию.
     */
    @Test
    void bringRetryForward_letsAnExporterWhoseLoopExitedStartAtOnce() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, 1)));
            ExporterFailure before = manager.getExporterFailures().get(key);

            assertEquals(0, manager.bringRetryForward(key),
                    "у вышедшего цикла ускорять некого: его поднимает следующий старт");
            assertEquals(before, manager.getExporterFailures().get(key),
                    "до исхода повтора на экране прежняя причина — ложного «работает» нет");

            clock.advance(Duration.ofSeconds(1));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"),
                    "после явного старта пауза подъёму не мешает");
            assertTrue(awaitCondition(() -> {
                ExporterFailure after = manager.getExporterFailures().get(key);
                return after != null && after.lastAttempt().isAfter(before.lastAttempt());
            }));

            ExporterFailure after = manager.getExporterFailures().get(key);
            assertNotNull(after);
            assertEquals(1, after.consecutiveFailures(), "явный старт сбрасывает серию");
            assertTrue(after.since().isAfter(before.since()), "следующий отказ начинает новую серию");
        }
    }

    /** Мутация 3 для живого цикла: ждущий паузу цикл просыпается сам, как только её сняли. */
    @Test
    void bringRetryForward_wakesALoopWaitingForThePause() throws IOException {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        AtomicInteger attempts = new AtomicInteger();

        try (ExportersManager manager = startedManager(constructorFailing(attempts))) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            reachThirdAttempt(attempts);

            assertEquals(1, manager.bringRetryForward(key), "живой цикл ждал паузу — его повтор ускорен");

            // Пауза после третьей попытки — 4 с; прошла секунда — restart-delay-sec от начала сна, —
            // и остаток обязан быть снят.
            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> attempts.get() == 4),
                    "цикл обязан повторить сессию, не дожидаясь снятой паузы");
            assertTrue(awaitCondition(() -> {
                ExporterFailure failure = manager.getExporterFailures().get(key);
                return failure != null && failure.consecutiveFailures() == 1;
            }), "повтор после явного старта начинает новую серию");
        }
    }

    /**
     * {@code startExporterByKey} — тоже явный старт: тот, кто зовёт менеджер из стартера без
     * сервера, получает снятие паузы без отдельного вызова.
     */
    @Test
    void startExporterByKey_bringsTheRetryForwardItself() throws IOException {
        Path cluster = tempDir.resolve("cluster");
        Files.createDirectories(cluster);
        Files.writeString(cluster.resolve("1CV8Clst.lst"), "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");
        infoBase("cluster/uuid1");
        String key = key(cluster.resolve("uuid1").toString(), "S1");
        ClstFolder folder = new ClstFolder();
        folder.setFolder(cluster.toString());
        folder.setTemplates(List.of(new TemplateItem(".*", "[IBNAME]")));

        try (ExportersManager manager = startedManager(configurationFailing())) {
            manager.addClstFolder(folder, List.of("S1"), "tag");
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, 1)));

            assertEquals(1, manager.startExporterByKey(key),
                    "явный старт поднимает экспортёр, не дожидаясь конца паузы");
        }
    }

    /** Композитный ключ — только свой экспортёр; голый путь — все экспортёры пути, как у подавления. */
    @Test
    void bringRetryForward_coversOneKeyOrEveryExporterOfThePath() throws IOException {
        String infoBase = infoBase("ib");
        String s1 = key(infoBase, "S1");
        String s2 = key(infoBase, "S2");

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S2"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, s1, 1)
                    && loopExitedWithAttempts(manager, s2, 1)));

            manager.bringRetryForward(s1);
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertFalse(manager.addDirectExporter(infoBase, "DB1", "S2"),
                    "композитный ключ снимает паузу только своему экспортёру");

            manager.bringRetryForward(infoBase);
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S2"),
                    "голый путь снимает паузу всем экспортёрам пути");
        }
    }

    // ── Снятие паузы при сохранении хранилища / config.json (#106) ────────────────────────────

    @Test
    void bringRetryForwardForStorage_wakesOnlyThatStorageAndUnqualifiedKeys() throws IOException {
        configuration.setRestartDelaySec(1);
        String ib1 = infoBase("ib-s1");
        String ib2 = infoBase("ib-s2");
        String keyS1 = key(ib1, "S1");
        String keyS2 = key(ib2, "S2");

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(ib1, "DB1", "S1"));
            assertTrue(manager.addDirectExporter(ib2, "DB2", "S2"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, keyS1, 1)
                    && loopExitedWithAttempts(manager, keyS2, 1)));

            assertEquals(1, manager.bringRetryForwardForStorage("S1"),
                    "пауза снята только у отказавшего экспортёра хранилища S1");
            assertTrue(manager.addDirectExporter(ib1, "DB1", "S1"),
                    "экспортёр хранилища S1 поднимается сразу");
            assertFalse(manager.addDirectExporter(ib2, "DB2", "S2"),
                    "пауза другого хранилища S2 остаётся нетронутой");
        }
    }

    @Test
    void applyConfigurationChanges_wakesALoopSleepingOnRetryPauseAndResetsSeries() throws IOException {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib-cfg");
        String key = key(infoBase, "S1");
        AtomicInteger attempts = new AtomicInteger();

        try (ExportersManager manager = startedManager(constructorFailing(attempts))) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            reachThirdAttempt(attempts);

            // После третьей попытки пауза 4 с. Сохранение config.json должно снять паузу и серию.
            manager.applyConfigurationChanges();
            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> attempts.get() == 4),
                    "applyConfigurationChanges будит цикл, спящий на паузе повторной попытки");
            assertTrue(awaitCondition(() -> {
                ExporterFailure failure = manager.getExporterFailures().get(key);
                return failure != null && failure.consecutiveFailures() == 1;
            }), "после applyConfigurationChanges следующий отказ начинает новую серию");
        }
    }

    // ── Различение причин отказа addDirectExporterWithOutcome (#108) ──────────────────────────

    @Test
    void addDirectExporterWithOutcome_distinguishesEveryRefusalReason() throws IOException {
        String missingPath = tempDir.resolve("no-log-dir").toString();
        Files.createDirectories(Path.of(missingPath));
        String ib1 = infoBase("ib-outcome-1");
        String ib2 = infoBase("ib-outcome-2");
        String key1 = key(ib1, "S1");

        try (ExportersManager manager = startedManager(configurationFailing())) {
            assertEquals(DirectStartResult.Outcome.LOG_NOT_FOUND,
                    manager.addDirectExporterWithOutcome(missingPath, "Missing", List.of("S1")).primaryOutcome());

            DirectStartResult first = manager.addDirectExporterWithOutcome(ib1, "DB1", List.of("S1"));
            assertTrue(first.started());
            assertEquals(DirectStartResult.Outcome.STARTED, first.primaryOutcome());
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key1, 1)));

            assertEquals(DirectStartResult.Outcome.RETRY_PAUSED,
                    manager.addDirectExporterWithOutcome(ib1, "DB1", List.of("S1")).primaryOutcome(),
                    "при активной паузе причина должна быть RETRY_PAUSED, а не общий отказ");

            manager.suppressExporter(key1);
            assertEquals(DirectStartResult.Outcome.SUPPRESSED,
                    manager.addDirectExporterWithOutcome(ib1, "DB1", List.of("S1")).primaryOutcome());
        }

        try (ExportersManager healthyManager = startedManager(_ -> new NoOpEventLogWriter())) {
            assertEquals(DirectStartResult.Outcome.STARTED,
                    healthyManager.addDirectExporterWithOutcome(ib1, "DB1", List.of("S1")).primaryOutcome());
            assertEquals(DirectStartResult.Outcome.ALREADY_RUNNING,
                    healthyManager.addDirectExporterWithOutcome(ib1, "DB1", List.of("S1")).primaryOutcome());
            assertEquals(DirectStartResult.Outcome.BINDING_CONFLICT,
                    healthyManager.addDirectExporterWithOutcome(ib2, "DB1", List.of("S1")).primaryOutcome());
        }
    }

    // ── Лог ─────────────────────────────────────────────────────────────────────────────────────

    /** Появление причины — ERROR со стектрейсом, повтор — WARN одной строкой, смена — снова ERROR. */
    @Test
    void failureLog_isFullOnAppearanceAndChange_andOneLineOnRepeat() throws IOException {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib");
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<String> reason = new AtomicReference<>("storage is misconfigured");
        StorageFactory factory = _ -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException(reason.get());
        };

        try (LogCapture log = new LogCapture();
             ExportersManager manager = startedManager(factory)) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> attempts.get() == 1));
            awaitLoopAsleep();
            clock.advance(Duration.ofSeconds(1));
            assertTrue(awaitCondition(() -> attempts.get() == 2));
            awaitLoopAsleep();
            reason.set("storage is misconfigured in another way");
            clock.advance(Duration.ofSeconds(2));
            assertTrue(awaitCondition(() -> attempts.get() == 3));
            awaitLoopAsleep();

            List<ILoggingEvent> events = log.failureEvents();
            assertEquals(3, events.size(), "по записи на попытку: " + events);

            assertEquals(Level.ERROR, events.get(0).getLevel());
            assertNotNull(events.get(0).getThrowableProxy(), "появление причины — со стектрейсом");

            assertEquals(Level.WARN, events.get(1).getLevel());
            assertNull(events.get(1).getThrowableProxy(), "повтор — одной строкой, без стектрейса");
            String repeat = events.get(1).getFormattedMessage();
            assertTrue(repeat.contains("attempt 2 in a row") && repeat.contains("next attempt in 2 s")
                            && repeat.contains("storage is misconfigured"),
                    "строка повтора несёт номер попытки, паузу и причину: " + repeat);

            assertEquals(Level.ERROR, events.get(2).getLevel());
            assertNotNull(events.get(2).getThrowableProxy(), "смена причины — снова полная запись");
        }
    }

    /** Отказ разрешения конфигурации и при появлении пишется одной строкой: его стек пуст. */
    @Test
    void configurationFailureLog_isOneLineOnAppearanceToo() throws IOException {
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");

        try (LogCapture log = new LogCapture();
             ExportersManager manager = startedManager(configurationFailing())) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, 1)));
            clock.advance(Duration.ofSeconds(5));
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));
            assertTrue(awaitCondition(() -> loopExitedWithAttempts(manager, key, 2)));

            List<ILoggingEvent> events = log.failureEvents();
            assertEquals(2, events.size(), "по записи на попытку: " + events);
            assertEquals(Level.ERROR, events.get(0).getLevel());
            assertNull(events.get(0).getThrowableProxy(), "стектрейс «Storage not found» диагностики не несёт");
            assertEquals(Level.WARN, events.get(1).getLevel());
        }
    }

    // ── Отказ внутри start(): причина держится до дошедшей до работы сессии (#110) ──────────────

    /**
     * Хранилище, которое отказывает не в конструкторе, а на чтении курсора внутри
     * {@code EventLogExporter#start()} — так отказывают Elasticsearch и OpenSearch при узле,
     * недоступном на старте сессии: подключаются они лениво, при чтении курсора.
     *
     * <p>Краснеет, если причину снимать раньше, чем сессия прочитала курсор: пока чтение второй
     * попытки выдано и висит, её уже не было бы на экране, а второй отказ записался бы полным ERROR
     * как появление, а не строкой повтора. Момент проверки задаёт тест — он держит будущее чтения,
     * — поэтому провал не проскакивает между опросами. Позитивная половина — третья попытка:
     * курсор прочитан, и причину снимает именно она.
     */
    @Test
    void failureInsideStart_staysVisibleUntilTheSessionReachesWork() throws Exception {
        configuration.setRestartDelaySec(1);
        String infoBase = infoBase("ib");
        String key = key(infoBase, "S1");
        CursorOnDemandWriter writer = new CursorOnDemandWriter();

        try (LogCapture log = new LogCapture();
             ExportersManager manager = startedManager(_ -> writer)) {
            assertTrue(manager.addDirectExporter(infoBase, "DB1", "S1"));

            writer.nextRead().completeExceptionally(new IllegalStateException("cursor index is unreachable"));
            assertTrue(awaitCondition(() -> manager.getExporterFailures().containsKey(key)));
            ExporterFailure first = manager.getExporterFailures().get(key);
            awaitLoopAsleep();
            clock.advance(Duration.ofSeconds(1));

            CompletableFuture<EventLogPosition> secondRead = writer.nextRead();
            assertEquals(first, manager.getExporterFailures().get(key),
                    "пока сессия не прочитала курсор, она не дошла до работы — причина на экране");
            assertEquals(1, manager.getFailingExportersCount(), "и в счёте отказавших тоже");

            secondRead.completeExceptionally(new IllegalStateException("cursor index is unreachable"));
            assertTrue(awaitCondition(() -> {
                ExporterFailure failure = manager.getExporterFailures().get(key);
                return failure != null && failure.consecutiveFailures() == 2;
            }));
            // Запись об отказе видна раньше, чем залогирована, — лог читается, когда цикл уже спит.
            awaitLoopAsleep();
            List<ILoggingEvent> events = log.failureEvents();
            assertEquals(2, events.size(), "по записи на попытку: " + events);
            assertEquals(Level.ERROR, events.get(0).getLevel(), "появление причины — полная запись");
            assertEquals(Level.WARN, events.get(1).getLevel(),
                    "та же причина на второй попытке — повтор, а не новое появление: " + events.get(1));
            clock.advance(Duration.ofSeconds(2));

            writer.nextRead().complete(null);
            assertTrue(awaitCondition(() -> manager.getExporterFailures().isEmpty()),
                    "курсор прочитан, журнал открыт — сессия дошла до работы, причина снята");
            assertEquals(0, manager.getFailingExportersCount());
        }
    }

    // ── Настройка ───────────────────────────────────────────────────────────────────────────────

    /** Потолок ниже базы сделал бы первую же паузу короче restart-delay-sec — менеджер не стартует. */
    @Test
    void start_rejectsACeilingBelowTheRestartDelay() {
        configuration.setRestartDelaySec(10);
        configuration.setMaxRestartDelaySec(5);

        try (ExportersManager manager = new ExportersManager(configuration, _ -> {
            throw new AssertionError("storage is never created");
        })) {
            assertThrows(ConfigurationException.class, manager::start);
        }
    }

    // ── Помощники ───────────────────────────────────────────────────────────────────────────────

    private ExportersManager startedManager(StorageFactory factory) {
        ExportersManager manager = new ExportersManager(configuration, factory);
        manager.setClock(clock);
        manager.start();
        return manager;
    }

    /** Инфобаза прямой регистрации: без {@code 1Cv8.lgf} экспортёр не стартует. */
    private String infoBase(String name) throws IOException {
        Path logFolder = tempDir.resolve(name).resolve("1Cv8Log");
        Files.createDirectories(logFolder);
        Files.createFile(logFolder.resolve("1Cv8.lgf"));
        return tempDir.resolve(name).toString();
    }

    private static String key(String path, String storageId) {
        return new ExporterKey(path, storageId).toKey();
    }

    /** Отказ разрешения конфигурации: цикл выходит, повторный подъём идёт через startSingleExporter. */
    private static StorageFactory configurationFailing() {
        return _ -> {
            throw new ConfigurationException("Storage not found: S1");
        };
    }

    /** Отказ конструктора хранилища: цикл не выходит и повторяет сессию сам. */
    private static StorageFactory constructorFailing(AtomicInteger attempts) {
        return _ -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException("API_KEY authentication requires apiKey");
        };
    }

    private static boolean loopExitedWithAttempts(ExportersManager manager, String key, int attempts) {
        ExporterFailure failure = manager.getExporterFailures().get(key);
        return !manager.getActiveExporters().contains(key)
                && failure != null && failure.consecutiveFailures() == attempts;
    }

    /** Три попытки подряд при restart-delay-sec = 1: паузы 1 и 2 с, после третьей — 4 с. */
    private void reachThirdAttempt(AtomicInteger attempts) {
        assertTrue(awaitCondition(() -> attempts.get() == 1));
        awaitLoopAsleep();
        clock.advance(Duration.ofSeconds(1));
        assertTrue(awaitCondition(() -> attempts.get() == 2));
        awaitLoopAsleep();
        clock.advance(Duration.ofSeconds(2));
        assertTrue(awaitCondition(() -> attempts.get() == 3));
        awaitLoopAsleep();
    }

    /**
     * Ждёт, пока цикл, только что отказавший, заснёт. Записывая отказ, он читает часы, потом читает
     * начало сна и дальше сверяется с часами каждые 200 мс. Три новых чтения — начало сна прочитано
     * при любом раскладе, и сдвиг часов после этого цикл увидит как прошедшее время. Другие чтения
     * сюда не примешиваются: пока тест ждёт, часы читает только цикл, а отказ записан и в лог
     * выведен до чтения начала сна.
     */
    private void awaitLoopAsleep() {
        long before = clock.reads();
        assertTrue(awaitCondition(() -> clock.reads() >= before + 3), "цикл обязан заснуть");
    }

    private static boolean awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return condition.getAsBoolean();
    }

    /** Условие держится секунду — пять шагов ожидания цикла, за которые он успел бы проснуться. */
    private static boolean staysTrue(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            if (!condition.getAsBoolean()) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        return condition.getAsBoolean();
    }
}
