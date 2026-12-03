package com.onec.log.manager.watch;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.onec.log.manager.watch.FakeWatch.FakeKey;
import com.onec.log.manager.watch.FolderWatchHub.Subscription;
import com.onec.log.testkit.CapturedLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** #161: одно наблюдение за папками на процесс. */
class FolderWatchHubTest {

    private static final String HANDLER_FAILED = "Handling a change in the watched folder ";
    private static final String STOPPED = "The folder watch stopped unexpectedly";
    private static final String STEP_FAILED = "A folder watch registration step failed";

    @TempDir
    Path tempDir;

    private final AtomicInteger markers = new AtomicInteger();

    /** {@code Error}, которого у настоящего наблюдения не бывает: отличим от любого чужого. */
    static final class InjectedError extends Error {
        InjectedError() {
            super("injected for the test");
        }
    }

    /** Записывает уведомления и MDC, с которым они пришли. */
    static final class Recorder implements FolderWatchHub.Listener {
        final List<WatchEvent<?>> events = new CopyOnWriteArrayList<>();
        final List<String> lost = new CopyOnWriteArrayList<>();
        final List<Throwable> broken = new CopyOnWriteArrayList<>();
        final List<String> mdc = new CopyOnWriteArrayList<>();
        final List<String> watching = new CopyOnWriteArrayList<>();
        volatile Runnable beforeEvents = () -> { };

        @Override
        public void onWatching() {
            watching.add(String.valueOf(MDC.get("infobase")));
        }

        @Override
        public void onEvents(List<WatchEvent<?>> batch) {
            beforeEvents.run();
            mdc.add(String.valueOf(MDC.get("infobase")));
            events.addAll(batch);
        }

        @Override
        public void onLost(String reason) {
            lost.add(reason);
        }

        @Override
        public void onBroken(Throwable cause) {
            broken.add(cause);
        }

        List<String> names() {
            return events.stream()
                    .map(e -> e.kind() == StandardWatchEventKinds.OVERFLOW ? "OVERFLOW" : e.context().toString())
                    .toList();
        }

        boolean quiet() {
            return events.isEmpty() && lost.isEmpty() && broken.isEmpty();
        }
    }

    private static FolderWatchHub hubOver(FakeWatch watch) {
        return new FolderWatchHub(() -> watch);
    }

    /**
     * Дожидается, пока общее наблюдение выполнит всё, что поставлено в очередь регистраций: регистрации идут по одной,
     * и когда зарегистрирована новая папка-метка, все прежние шаги завершены.
     */
    private void settle(FolderWatchHub hub, FakeWatch watch) {
        Path marker = tempDir.resolve("settle-" + markers.incrementAndGet());
        hub.subscribe(marker, Set.of(ENTRY_CREATE), new Recorder());
        await().atMost(5, SECONDS).until(() -> !watch.registrations(marker).isEmpty());
    }

    /**
     * T6. Два подписчика одной папки с разными видами событий: регистрация объединением — повторная регистрация в том
     * же {@code WatchService} заменяет набор событий; первая отписка ключ не отменяет, последняя отменяет.
     */
    @Test
    void sameFolder_registersUnionOfKinds_andCancelsKeyWithLastSubscriber() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        try (FolderWatchHub hub = hubOver(watch)) {
            Subscription first = hub.subscribe(folder, Set.of(ENTRY_CREATE), new Recorder());
            settle(hub, watch);
            assertEquals(Set.of(ENTRY_CREATE), watch.registrations(folder).getLast().kinds());
            Subscription second = hub.subscribe(folder, Set.of(ENTRY_MODIFY), new Recorder());
            settle(hub, watch);

            assertEquals(Set.of(ENTRY_CREATE, ENTRY_MODIFY), watch.registrations(folder).getLast().kinds(),
                    "регистрация объединением видов: иначе первый подписчик остался бы без своих событий");
            FakeKey key = watch.key(folder);

            first.close();
            settle(hub, watch);
            assertFalse(key.isCancelled(), "у папки остался подписчик: ключ живёт");

            second.close();
            await().atMost(5, SECONDS).until(key::isCancelled);
        }
    }

    /** T7. События ключа доходят до всех подписчиков этой папки и только до них. */
    @Test
    void events_reachEverySubscriberOfTheFolder_andOnlyThem() {
        FakeWatch watch = new FakeWatch();
        Path x = tempDir.resolve("x");
        Path y = tempDir.resolve("y");
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        Recorder c = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(x, Set.of(ENTRY_CREATE), a);
            hub.subscribe(x, Set.of(ENTRY_CREATE), b);
            hub.subscribe(y, Set.of(ENTRY_CREATE), c);
            settle(hub, watch);

            watch.fire(x, ENTRY_CREATE, "x1.lgp");
            watch.fire(y, ENTRY_CREATE, "y1.lgp");
            watch.fire(x, ENTRY_CREATE, "x2.lgp");
            await().atMost(5, SECONDS).until(() -> a.names().size() == 2 && b.names().size() == 2);
            await().atMost(5, SECONDS).until(() -> !c.names().isEmpty());

            assertEquals(List.of("x1.lgp", "x2.lgp"), a.names());
            assertEquals(List.of("x1.lgp", "x2.lgp"), b.names());
            assertEquals(List.of("y1.lgp"), c.names());
        }
    }

    /** T8. Ключ одной папки стал невалидным: {@code onLost} только её подписчикам, другая папка живёт. */
    @Test
    void invalidKey_losesOnlyItsFolder() {
        FakeWatch watch = new FakeWatch();
        Path x = tempDir.resolve("x");
        Path y = tempDir.resolve("y");
        Recorder a = new Recorder();
        Recorder c = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(x, Set.of(ENTRY_CREATE), a);
            hub.subscribe(y, Set.of(ENTRY_CREATE), c);
            settle(hub, watch);

            watch.invalidate(x);
            await().atMost(5, SECONDS).until(() -> !a.lost.isEmpty());
            assertEquals(List.of(FolderWatchHub.INVALID_KEY), a.lost);

            watch.fire(y, ENTRY_CREATE, "y1.lgp");
            await().atMost(5, SECONDS).until(() -> !c.names().isEmpty());
            assertEquals(List.of("y1.lgp"), c.names());
            assertTrue(c.lost.isEmpty() && c.broken.isEmpty(), "другая папка наблюдается дальше");
            assertTrue(a.broken.isEmpty());
        }
    }

    /**
     * T9. {@code take()} бросает {@code Error}: одна строка ERROR со стектрейсом; {@code onBroken} каждому подписчику;
     * новая подписка получает {@code onBroken} сразу.
     */
    @Test
    void deathOfTheThread_isLoggedOnce_andBreaksEverySubscription() {
        FakeWatch watch = new FakeWatch();
        Recorder a = new Recorder();
        Recorder c = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(tempDir.resolve("x"), Set.of(ENTRY_CREATE), a);
            hub.subscribe(tempDir.resolve("y"), Set.of(ENTRY_CREATE), c);
            settle(hub, watch);

            watch.failTake(new InjectedError());
            await().atMost(5, SECONDS).until(() -> !a.broken.isEmpty() && !c.broken.isEmpty());
            assertInstanceOf(InjectedError.class, a.broken.getFirst());
            assertInstanceOf(InjectedError.class, c.broken.getFirst());

            List<ILoggingEvent> errors = log.events(Level.ERROR, STOPPED);
            assertEquals(1, errors.size());
            assertNotNull(errors.getFirst().getThrowableProxy(), "неожиданное — со стектрейсом");
            assertEquals(InjectedError.class.getName(), errors.getFirst().getThrowableProxy().getClassName());

            Recorder late = new Recorder();
            hub.subscribe(tempDir.resolve("z"), Set.of(ENTRY_CREATE), late);
            assertEquals(1, late.broken.size(), "подписка на мёртвое наблюдение получает onBroken сразу");
            assertInstanceOf(InjectedError.class, late.broken.getFirst());
            assertEquals(1, log.events(Level.ERROR, STOPPED).size(), "гибель пишется один раз");
        }
    }

    /**
     * T10. {@code WatchService} не создался: одна строка ERROR; каждая подписка сразу получает {@code onBroken};
     * создать наблюдение пытались один раз.
     */
    @Test
    void failedCreation_isLoggedOnce_andBreaksEverySubscriptionAtOnce() {
        AtomicInteger opens = new AtomicInteger();
        IOException limit = new IOException("User limit of inotify instances reached or too many open files");
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = new FolderWatchHub(() -> {
                 opens.incrementAndGet();
                 throw limit;
             })) {
            Recorder a = new Recorder();
            Recorder b = new Recorder();
            hub.subscribe(tempDir.resolve("x"), Set.of(ENTRY_CREATE), a);
            hub.subscribe(tempDir.resolve("y"), Set.of(ENTRY_CREATE), b);

            assertEquals(List.of(limit), a.broken);
            assertEquals(List.of(limit), b.broken);
            assertEquals(1, opens.get(), "без повторных попыток");
            List<ILoggingEvent> errors = log.events(Level.ERROR);
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().getFormattedMessage().startsWith("Could not create the folder watch: "
                    + "java.io.IOException: User limit of inotify instances"), errors.getFirst().getFormattedMessage());
            assertNull(errors.getFirst().getThrowableProxy(), "причина среды — одной строкой");
        }
    }

    /**
     * T11. {@code OVERFLOW}: ключ отменён, папка зарегистрирована заново, уведомление — после регистрации; события
     * нового ключа доходят.
     */
    @Test
    void overflow_reregistersTheFolder_beforeNotifying() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Recorder a = new Recorder();
        AtomicInteger registrationsWhenNotified = new AtomicInteger(-1);
        a.beforeEvents = () -> registrationsWhenNotified.compareAndSet(-1, watch.registrations(folder).size());
        try (FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);
            settle(hub, watch);
            FakeKey overflowed = watch.key(folder);

            watch.overflow(folder);
            await().atMost(5, SECONDS).until(() -> a.names().contains("OVERFLOW"));

            assertTrue(overflowed.isCancelled(), "ключ после переполнения отменён");
            assertEquals(2, registrationsWhenNotified.get(), "подписчик узнаёт о переполнении после новой регистрации");
            FakeKey fresh = watch.key(folder);
            assertNotSame(overflowed, fresh);
            assertEquals(Set.of(ENTRY_CREATE), watch.registrations(folder).get(1).kinds());

            watch.fire(folder, ENTRY_CREATE, "after.lgp");
            await().atMost(5, SECONDS).until(() -> a.names().contains("after.lgp"));
            assertTrue(a.lost.isEmpty());
        }
    }

    /**
     * T12. Регистрация висит (поток JDK на недоступной сетевой папке): {@code subscribe} вернулся сразу; через 5 с —
     * {@code onLost} с причиной и WARN общего наблюдения; поздно завершившаяся регистрация отменила свой ключ.
     */
    @Test
    void hungRegistration_isLostAfterFiveSeconds_andItsLateKeyIsCancelled() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("share");
        CountDownLatch release = new CountDownLatch(1);
        watch.blockRegistration(folder, release);
        Recorder a = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            long start = System.nanoTime();
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);
            long subscribeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(subscribeMs < 1_000, "subscribe не ждёт регистрацию, а ждал " + subscribeMs + " мс");

            await().atMost(8, SECONDS).until(() -> !a.lost.isEmpty());
            long lostMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(lostMs >= 4_500, "onLost — по истечении 5 с, а пришёл через " + lostMs + " мс");
            assertEquals(List.of(FolderWatchHub.REGISTRATION_TIMED_OUT), a.lost);
            assertEquals(1, log.events(Level.WARN, "Registering the folder " + folder).size());

            release.countDown();
            await().atMost(5, SECONDS).until(() -> watch.registrations(folder).size() == 1);
            FakeKey late = watch.registrations(folder).getFirst().key();
            await().atMost(5, SECONDS).until(late::isCancelled);
            assertTrue(a.events.isEmpty() && a.broken.isEmpty());
            assertEquals(List.of(), a.watching, "потерянная подписка не наблюдает и после поздней регистрации");
        } finally {
            release.countDown();
        }
    }

    /**
     * T41 (ревью р.2). Перерегистрация после {@code OVERFLOW} не дождалась очереди — поток регистраций висит на другой
     * папке, — и через 5 с подписчик теряет папку. Когда очередь дошла, ключ переполнения отменяется: несброшенный, он
     * остался бы сигнальным, и следующая регистрация папки вернула бы его — {@code onWatching}, и ни одного события.
     */
    @Test
    void reregistrationLostInTheQueue_cancelsTheOverflowedKey() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Path share = tempDir.resolve("share");
        CountDownLatch release = new CountDownLatch(1);
        Recorder a = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);
            settle(hub, watch);
            FakeKey overflowed = watch.key(folder);
            watch.blockRegistration(share, release);
            hub.subscribe(share, Set.of(ENTRY_CREATE), new Recorder()); // перед перерегистрацией в очереди

            watch.overflow(folder);
            await().atMost(8, SECONDS).until(() -> !a.lost.isEmpty());
            assertTrue(a.lost.getFirst().startsWith("re-registering the folder after an overflow"), a.lost.getFirst());
            assertFalse(overflowed.isCancelled(), "до перерегистрации очередь ещё не дошла");

            release.countDown();
            settle(hub, watch);
            assertTrue(overflowed.isCancelled(), "ключ переполнения, потерянный в очереди, отменён");
            assertEquals(1, watch.registrations(folder).size(), "потерянная папка заново не регистрировалась");

            Recorder b = new Recorder();
            hub.subscribe(folder, Set.of(ENTRY_CREATE), b);
            await().atMost(5, SECONDS).until(() -> !b.watching.isEmpty());
            assertNotSame(overflowed, watch.key(folder), "новая подписка — на новом ключе");
        } finally {
            release.countDown();
        }
    }

    /** T13. Обработчик одного подписчика бросает {@code Error}: ERROR; другой событие получил; следующее доходит. */
    @Test
    void failingListener_doesNotDepriveTheOthers() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Recorder failing = new Recorder();
        AtomicInteger calls = new AtomicInteger();
        failing.beforeEvents = () -> {
            if (calls.incrementAndGet() == 1) {
                throw new InjectedError();
            }
        };
        Recorder other = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(folder, Set.of(ENTRY_CREATE), failing); // первым: его сбой — до вызова второго
            hub.subscribe(folder, Set.of(ENTRY_CREATE), other);
            settle(hub, watch);

            watch.fire(folder, ENTRY_CREATE, "first.lgp");
            await().atMost(5, SECONDS).until(() -> other.names().contains("first.lgp"));
            List<ILoggingEvent> errors = log.events(Level.ERROR, HANDLER_FAILED);
            assertEquals(1, errors.size());
            assertEquals(InjectedError.class.getName(), errors.getFirst().getThrowableProxy().getClassName());

            watch.fire(folder, ENTRY_CREATE, "second.lgp");
            await().atMost(5, SECONDS).until(() -> failing.names().contains("second.lgp")
                    && other.names().contains("second.lgp"));
            assertTrue(failing.broken.isEmpty() && other.broken.isEmpty(), "поток наблюдения жив");
        }
    }

    /** T14. Обработчики вызываются с MDC, запомненным при подписке: строки называют информационную базу. */
    @Test
    void listeners_runWithTheMdcOfTheirSubscription() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Recorder first = new Recorder();
        Recorder second = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            MDC.put("infobase", "ib-1");
            hub.subscribe(folder, Set.of(ENTRY_CREATE), first);
            MDC.put("infobase", "ib-2");
            hub.subscribe(folder, Set.of(ENTRY_CREATE), second);
            MDC.remove("infobase");
            settle(hub, watch);

            watch.fire(folder, ENTRY_CREATE, "a.lgp");
            await().atMost(5, SECONDS).until(() -> !first.mdc.isEmpty() && !second.mdc.isEmpty());
            assertEquals(List.of("ib-1"), first.mdc);
            assertEquals(List.of("ib-2"), second.mdc);
        } finally {
            MDC.remove("infobase");
        }
    }

    /**
     * T15. {@code close()}: ни {@code onLost}, ни {@code onBroken}, ни WARN, ни ERROR — и у присоединённой подписки, и
     * у той, чья регистрация висит и истекла бы после закрытия; наблюдение закрыто.
     */
    @Test
    void close_isSilent() {
        FakeWatch watch = new FakeWatch();
        Path hung = tempDir.resolve("share");
        CountDownLatch release = new CountDownLatch(1);
        watch.blockRegistration(hung, release);
        Recorder attached = new Recorder();
        Recorder pending = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class)) {
            FolderWatchHub hub = hubOver(watch);
            hub.subscribe(tempDir.resolve("logs"), Set.of(ENTRY_CREATE), attached);
            settle(hub, watch);
            hub.subscribe(hung, Set.of(ENTRY_CREATE), pending);

            hub.close();
            assertTrue(watch.isClosed());

            // Срок регистрации висящей подписки истекает уже после закрытия.
            await().pollDelay(Duration.ofMillis(5_500)).atMost(7, SECONDS).until(() -> true);
            assertTrue(attached.quiet(), "закрытие — не потеря и не гибель");
            assertTrue(pending.quiet(), "истёкшая после закрытия регистрация — не потеря");
            assertEquals(List.of(), log.events(Level.WARN));
            assertEquals(List.of(), log.events(Level.ERROR));
        } finally {
            release.countDown();
        }
    }

    /** T16. Закрытие подставного наблюдения висит: {@code close()} возвращается не позже ~5 с, с WARN. */
    @Test
    void hungClose_returnsWithinFiveSeconds_withWarn() {
        FakeWatch watch = new FakeWatch();
        CountDownLatch release = new CountDownLatch(1);
        watch.blockClose(release);
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class)) {
            FolderWatchHub hub = hubOver(watch);
            long start = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(8), hub::close, "закрытие не должно ждать без предела");
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs >= 4_500, "закрытие ждёт до 5 с, а ждало " + elapsedMs + " мс");
            assertEquals(1, log.events(Level.WARN, "Closing the folder watch did not finish within 5 s").size());
        } finally {
            release.countDown();
        }
    }

    /** T17. После закрытия подписки её обработчик уведомлений не получает. */
    @Test
    void closedSubscription_getsNoNotifications() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Recorder gone = new Recorder();
        Recorder staying = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            Subscription subscription = hub.subscribe(folder, Set.of(ENTRY_CREATE), gone);
            hub.subscribe(folder, Set.of(ENTRY_CREATE), staying);
            settle(hub, watch);

            subscription.close();
            watch.fire(folder, ENTRY_CREATE, "a.lgp");
            watch.invalidate(folder);
            await().atMost(5, SECONDS).until(() -> !staying.lost.isEmpty());

            assertEquals(List.of("a.lgp"), staying.names());
            assertTrue(gone.quiet(), "закрытая подписка ничего не получает");
        }
    }

    /** T18. Поток {@code folder-watch} прерван не закрытием — гибель: {@code onBroken} с {@code InterruptedException}. */
    @Test
    void interruptNotByClose_isDeath() {
        FakeWatch watch = new FakeWatch();
        Recorder a = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(tempDir.resolve("logs"), Set.of(ENTRY_CREATE), a);
            settle(hub, watch);
            await().atMost(5, SECONDS).until(() -> watch.taker() != null);
            assertEquals("folder-watch", watch.taker().getName());
            assertFalse(watch.taker().isVirtual(), "один платформенный поток на процесс");

            watch.taker().interrupt();

            await().atMost(5, SECONDS).until(() -> !a.broken.isEmpty());
            assertInstanceOf(InterruptedException.class, a.broken.getFirst());
            assertEquals(1, log.events(Level.ERROR, STOPPED).size());
        }
    }

    /**
     * {@code onWatching} — один раз, когда папка зарегистрирована, с MDC подписки: подписчик перечитывает то, что
     * изменилось между подпиской и регистрацией и событий не дало.
     */
    @Test
    void onWatching_comesOnceTheFolderIsRegistered() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("cluster");
        CountDownLatch release = new CountDownLatch(1);
        watch.blockRegistration(folder, release);
        Recorder a = new Recorder();
        try (FolderWatchHub hub = hubOver(watch)) {
            MDC.put("infobase", "ib-1");
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);
            MDC.remove("infobase");
            assertEquals(List.of(), a.watching, "папка ещё не зарегистрирована");

            release.countDown();
            await().atMost(5, SECONDS).until(() -> !a.watching.isEmpty());
            assertEquals(List.of("ib-1"), a.watching);

            watch.overflow(folder);
            await().atMost(5, SECONDS).until(() -> a.names().contains("OVERFLOW"));
            assertEquals(List.of("ib-1"), a.watching, "перерегистрация после переполнения — не новая подписка");
        } finally {
            release.countDown();
            MDC.remove("infobase");
        }
    }

    /** Подписка на закрытое наблюдение ничего не получает и ничего не регистрирует. */
    @Test
    void subscriptionAfterClose_isInert() {
        FakeWatch watch = new FakeWatch();
        Recorder late = new Recorder();
        FolderWatchHub hub = hubOver(watch);
        hub.close();

        hub.subscribe(tempDir.resolve("logs"), Set.of(ENTRY_CREATE), late).close();

        assertTrue(late.quiet());
        assertEquals(List.of(), watch.registrations());
    }

    /**
     * T36 (ревью р.1). Регистрация бросила {@code Error}: подписчик сразу теряет папку с настоящей причиной, а не через
     * 5 с с выдуманной повисшей шарой; регистратор пишет ERROR со стектрейсом один раз и регистрирует дальше.
     */
    @Test
    void errorInRegistration_losesTheFolderAtOnceWithItsCause() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("x");
        watch.failRegistration(folder, new InjectedError());
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            long start = System.nanoTime();
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);

            await().atMost(8, SECONDS).until(() -> !a.lost.isEmpty());
            long lostMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(List.of(new InjectedError().toString()), a.lost);
            assertTrue(lostMs < 4_000, "onLost — сразу, а пришёл через " + lostMs + " мс");
            List<ILoggingEvent> errors = log.events(Level.ERROR, STEP_FAILED);
            assertEquals(1, errors.size());
            assertEquals(InjectedError.class.getName(), errors.getFirst().getThrowableProxy().getClassName());

            hub.subscribe(tempDir.resolve("y"), Set.of(ENTRY_CREATE), b);
            await().atMost(5, SECONDS).until(() -> !b.watching.isEmpty());
            assertTrue(a.broken.isEmpty() && b.lost.isEmpty(), "сбой одной регистрации — не гибель наблюдения");
        }
    }

    /**
     * T37 (ревью р.1). Перерегистрация после {@code OVERFLOW} бросила {@code Error}: подписчики папки сразу теряют её
     * с настоящей причиной, а не через 5 с по таймауту перерегистрации.
     */
    @Test
    void errorInReregistration_losesTheFolderAtOnceWithItsCause() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("logs");
        Recorder a = new Recorder();
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = hubOver(watch)) {
            hub.subscribe(folder, Set.of(ENTRY_CREATE), a);
            settle(hub, watch);
            watch.failRegistration(folder, new InjectedError());

            long start = System.nanoTime();
            watch.overflow(folder);
            await().atMost(8, SECONDS).until(() -> !a.lost.isEmpty());
            long lostMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(List.of(new InjectedError().toString()), a.lost);
            assertTrue(lostMs < 4_000, "onLost — сразу, а пришёл через " + lostMs + " мс");
            assertEquals(1, log.events(Level.ERROR, STEP_FAILED).size());
            assertTrue(a.events.isEmpty() && a.broken.isEmpty());
        }
    }

    /**
     * T38 (ревью р.1). {@code WatchService} не создался по неожиданной причине: одна строка ERROR со стектрейсом —
     * подписчики называют только причину и ссылаются на эту строку.
     */
    @Test
    void unexpectedFailureToCreate_isLoggedOnceWithTheStackTrace() {
        IllegalStateException unexpected = new IllegalStateException("injected for the test");
        try (CapturedLog log = CapturedLog.of(FolderWatchHub.class);
             FolderWatchHub hub = new FolderWatchHub(() -> {
                 throw unexpected;
             })) {
            Recorder a = new Recorder();
            hub.subscribe(tempDir.resolve("x"), Set.of(ENTRY_CREATE), a);

            assertEquals(List.of(unexpected), a.broken);
            List<ILoggingEvent> errors = log.events(Level.ERROR);
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().getFormattedMessage().startsWith("Could not create the folder watch. "),
                    errors.getFirst().getFormattedMessage());
            assertNotNull(errors.getFirst().getThrowableProxy(), "неожиданное — со стектрейсом");
            assertEquals(IllegalStateException.class.getName(), errors.getFirst().getThrowableProxy().getClassName());
        }
    }

    /**
     * T39 (ревью #161). Гонка {@code attach(S2)} + {@code OVERFLOW(K1)} + {@code unsubscribe(S1)} на одной папке:
     * {@code attach(S2)} успевает занять несброшенный ключ {@code K1} до {@code reregister(overflow)}. Без фикса
     * {@code K1} навсегда остаётся в {@code SIGNALLED} и {@code S2} не получает ни одного события; с фиксом
     * {@code reregister} отменяет {@code K1} и перерегистрирует папку {@code S2} под свежим ключом.
     */
    @Test
    void attachRacingWithOverflowAndUnsubscribe_doesNotLeaveKeySignalledForever() {
        FakeWatch watch = new FakeWatch();
        Path folder = tempDir.resolve("shared");
        Path blockerFolder = tempDir.resolve("blocker");
        CountDownLatch gate = new CountDownLatch(1);
        Recorder s1 = new Recorder();
        Recorder s2 = new Recorder();
        Recorder blocker = new Recorder();

        try (FolderWatchHub hub = hubOver(watch)) {
            FolderWatchHub.Subscription sub1 = hub.subscribe(folder, Set.of(ENTRY_CREATE), s1);
            await().atMost(5, SECONDS).until(() -> !s1.watching.isEmpty());
            FakeWatch.FakeKey firstKey = watch.key(folder);

            // Удерживаем поток регистраций, чтобы выстроить точный порядок в очереди: attach(S2) -> reregister -> cancel.
            watch.blockRegistration(blockerFolder, gate);
            hub.subscribe(blockerFolder, Set.of(ENTRY_CREATE), blocker);

            hub.subscribe(folder, Set.of(ENTRY_CREATE), s2);
            watch.overflow(folder);
            // Ждём, пока dispatch обработает OVERFLOW и поставит reregister в очередь, прежде чем снимать S1.
            await().atMost(5, SECONDS).until(() -> !firstKey.hasPendingEvents());
            sub1.close();

            gate.countDown();
            await().atMost(5, SECONDS).until(() -> !s2.watching.isEmpty());
            await().atMost(5, SECONDS).until(firstKey::isCancelled);
            settle(hub, watch);

            assertNotSame(firstKey, watch.key(folder), "S2 должен получить свежий ключ вместо несброшенного K1");

            watch.fire(folder, ENTRY_CREATE, "after.lgp");
            await().atMost(5, SECONDS).until(() -> s2.events.stream()
                    .anyMatch(e -> Path.of("after.lgp").equals(e.context())));
            assertTrue(s2.lost.isEmpty() && s2.broken.isEmpty());
        }
    }

    /** T40 (ревью #161). {@code subscribe} сразу отвергает {@code null}-аргументы, не откладывая NPE на поток доставки. */
    @Test
    void subscribe_rejectsNullListener() {
        FakeWatch watch = new FakeWatch();
        try (FolderWatchHub hub = hubOver(watch)) {
            assertThrows(NullPointerException.class,
                    () -> hub.subscribe(tempDir.resolve("x"), Set.of(ENTRY_CREATE), null));
        }
    }
}
