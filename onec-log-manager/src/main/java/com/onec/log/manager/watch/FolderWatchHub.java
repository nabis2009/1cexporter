package com.onec.log.manager.watch;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Одно наблюдение за папками на процесс: папки журналов информационных баз и каталоги кластеров идут через один
 * {@link WatchService}.
 *
 * <p>Каждый {@code WatchService} на Linux — свой экземпляр inotify, три дескриптора и свой поток JDK, а лимит
 * экземпляров ({@code fs.inotify.max_user_instances}, по умолчанию 128) считается на пользователя и в Docker без
 * userns-remap делится с хостом. Через общее наблюдение экземпляр один при любом числе баз; дальше упирается только
 * {@code max_user_watches}, а нужна одна watch на папку.
 *
 * <p><strong>Потоки и обработчики.</strong> Ключи ждёт один платформенный daemon-поток {@code folder-watch}: он отдаёт
 * события, потерю невалидного ключа и гибель наблюдения. Исход регистрации ({@link Listener#onWatching},
 * {@link Listener#onLost}) и события после {@code OVERFLOW} приходят с потоков регистраций и таймаутов, а
 * {@link Listener#onBroken} мёртвого с рождения наблюдения — на потоке подписывающегося. Вызовы одной подписки могут
 * идти одновременно с разных потоков, поэтому обработчик потокобезопасен и не блокируется: подаёт сигнал своему потоку
 * и пишет строку лога, а работу делает тот поток. Он вызывается с MDC, запомненным при подписке, — строки называют
 * информационную базу. Сбой обработчика, {@link Error} тоже, пишется ERROR, остальные подписчики событие получают,
 * поток живёт (ADR-0018).
 *
 * <p><strong>Папка с несколькими подписчиками.</strong> Подписки ведутся по {@link WatchKey}: повторная регистрация
 * папки в том же {@code WatchService} заменяет набор событий, а не объединяет, поэтому папка регистрируется
 * объединением видов событий всех её подписчиков. Ключ отменяется с уходом последнего подписчика. Каждый подписчик
 * получает только события своих видов и {@code OVERFLOW}.
 *
 * <p><strong>Регистрация не ждёт бесконечно.</strong> Регистрация, отмена ключа и закрытие ждут ответа потока JDK,
 * не отзываясь на прерывание, а поток JDK может повиснуть на недоступной сетевой папке. Поэтому {@link #subscribe}
 * возвращается сразу, а регистрация идёт отдельно, по очереди на своём потоке. Не завершилась за 5 с — подписчику
 * {@link Listener#onLost}; завершилась позже — ключ, на который никто не подписан, отменяется. {@link #close()} ждёт
 * не дольше 5 с. Повисшая папка задерживает все: поток JDK у них общий.
 *
 * <p><strong>{@code OVERFLOW}</strong> — «могло измениться что угодно». Ключ папки отменяется, папка регистрируется
 * заново, и только потом подписчики получают события: их перечитывание идёт уже при новом наблюдении. Так на всех ОС:
 * на Windows в JDK 25 ключ после переполнения буфера остаётся валидным, но событий больше не получает (JDK-8171432).
 *
 * <p><strong>Сбои — без перезапуска</strong> (ADR-0019):
 * <ul>
 *   <li>ключ папки стал невалидным или регистрация не удалась — {@link Listener#onLost} только подписчикам этой
 *       папки, остальные живут дальше; сбой регистрации, {@link Error} тоже, сообщается сразу со своей причиной;</li>
 *   <li>поток {@code folder-watch} вышел не по {@link #close()} — одна строка ERROR со стектрейсом, каждый подписчик
 *       получает {@link Listener#onBroken}, новая подписка — сразу;</li>
 *   <li>{@code WatchService} не создался — одна строка ERROR (неожиданная причина — со стектрейсом, причина среды,
 *       {@link IOException}, — без), наблюдение мертво с рождения, повторных попыток нет; каждая подписка сразу
 *       получает {@link Listener#onBroken}.</li>
 * </ul>
 * После возврата {@link #close()} новых уведомлений нет. Обработчик, которого другой поток уже начал вызывать, может
 * закончить позже: закрытие обработчиков не ждёт.
 */
public final class FolderWatchHub implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(FolderWatchHub.class);

    /** Предел ожидания регистрации папки и закрытия наблюдения. */
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    static final String INVALID_KEY = "the watch key is no longer valid (the folder was removed, renamed or unmounted)";
    static final String REGISTRATION_TIMED_OUT = "registering the folder did not finish within " + TIMEOUT.toSeconds() + " s";

    private static final String WITHOUT_THE_WATCH = "Log folders are read by polling once per readingTimeout, and "
            + "cluster folders are not watched until the manager is restarted.";

    /**
     * Подписчик на изменения папки. Методы вызываются с MDC, запомненным при подписке, с разных потоков — общего
     * наблюдения, а {@link #onBroken} мёртвого с рождения наблюдения и с потока подписывающегося, — бывает,
     * одновременно: они потокобезопасны и не блокируются.
     */
    public interface Listener {

        /**
         * Папка зарегистрирована: изменения с этого момента приходят событиями. Вызывается один раз на подписку. Что
         * изменилось между подпиской и регистрацией, событий не дало: кому это важно, перечитывает состояние здесь.
         */
        default void onWatching() {
            // большинству подписчиков достаточно событий
        }

        /**
         * В папке что-то изменилось.
         *
         * @param events события видов, на которые подписан подписчик, и {@code OVERFLOW} — «могло измениться что
         *               угодно»; не пустой
         */
        void onEvents(List<WatchEvent<?>> events);

        /**
         * Наблюдение за этой папкой потеряно: ключ стал невалидным, регистрация не удалась или не ответила вовремя.
         * Уведомлений по подписке больше не будет; чтобы наблюдать дальше, нужна новая подписка.
         *
         * @param reason причина одной строкой
         */
        void onLost(String reason);

        /**
         * Общее наблюдение мертво: его поток вышел не по закрытию или {@code WatchService} не создался. Уведомлений
         * больше не будет ни по одной подписке, новые подписки получают этот вызов сразу.
         *
         * @param cause причина; общее наблюдение её уже записало — неожиданную со стектрейсом, причину среды
         *              ({@link IOException} при создании) одной строкой
         */
        void onBroken(Throwable cause);
    }

    /**
     * Подписка на папку. Закрытие идемпотентно. После его возврата новых уведомлений по подписке нет, а начатое на
     * другом потоке может закончиться позже.
     */
    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Наблюдение, через которое работает общее: регистрирует папку, отдаёт ключи с событиями, закрывается.
     *
     * @apiNote Шов для тестов: в продакшене — {@code WatchService} файловой системы по умолчанию. Регистрация — внутри
     *          шва: {@code Path#register} принимает только {@code WatchService} своего провайдера.
     */
    interface Watch extends Closeable {
        WatchKey register(Path folder, Set<WatchEvent.Kind<Path>> kinds) throws IOException;

        WatchKey take() throws InterruptedException;

        @Override
        void close() throws IOException;
    }

    /** Создаёт наблюдение; вызывается один раз, в конструкторе. */
    @FunctionalInterface
    interface WatchFactory {
        Watch open() throws IOException;
    }

    private enum State { PENDING, ATTACHED, LOST, CLOSED }

    private final ReentrantLock lock = new ReentrantLock();
    /** Папки с подписчиками по ключу. Под {@link #lock}. */
    private final Map<WatchKey, Folder> folders = new HashMap<>();
    /** Ключ по пути, которым папку регистрировали. Под {@link #lock}. */
    private final Map<Path, WatchKey> keysByPath = new HashMap<>();
    /** Подписки, чья регистрация ещё идёт. Под {@link #lock}. */
    private final Set<Sub> pending = new LinkedHashSet<>();
    /** Регистрации и отмены ключей — по одной: регистрация, выполненная последней, несёт текущее объединение видов. */
    private final BlockingQueue<Runnable> registrations = new LinkedBlockingQueue<>();
    private final Executor timeouts = CompletableFuture.delayedExecutor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS,
            task -> Thread.ofVirtual().name("folder-watch-timeout").start(task));
    private final @Nullable Watch watch;
    private final @Nullable Thread dispatcher;
    private final @Nullable Thread registrar;
    /** Почему общее наблюдение мертво; {@code null} — живо. Под {@link #lock}. */
    private @Nullable Throwable brokenCause;
    /** Под {@link #lock}. */
    private boolean closed;

    /** Наблюдение через {@code WatchService} файловой системы по умолчанию. */
    public FolderWatchHub() {
        this(FolderWatchHub::defaultWatch);
    }

    /** @apiNote Exposed for tests only: replaces creating the watch. */
    FolderWatchHub(WatchFactory factory) {
        Watch opened = null;
        try {
            opened = factory.open();
        } catch (IOException e) { // a cause of the environment, such as the inotify instance limit: one line
            brokenCause = e;
            logger.error("Could not create the folder watch: {}. " + WITHOUT_THE_WATCH, e.toString());
        } catch (RuntimeException e) { // unexpected: its stack trace is written here once, the subscribers name it only
            brokenCause = e;
            logger.error("Could not create the folder watch. " + WITHOUT_THE_WATCH, e);
        }
        Watch source = opened;
        this.watch = source;
        if (source == null) {
            this.dispatcher = null;
            this.registrar = null;
            return;
        }
        this.registrar = Thread.ofVirtual().name("folder-watch-registrar").start(this::runRegistrar);
        this.dispatcher = Thread.ofPlatform().daemon().name("folder-watch").start(() -> runDispatcher(source));
    }

    static Watch defaultWatch() throws IOException {
        WatchService service = FileSystems.getDefault().newWatchService();
        return new Watch() {
            @Override
            public WatchKey register(Path folder, Set<WatchEvent.Kind<Path>> kinds) throws IOException {
                return folder.register(service, kinds.toArray(new WatchEvent.Kind<?>[0]));
            }

            @Override
            public WatchKey take() throws InterruptedException {
                return service.take();
            }

            @Override
            public void close() throws IOException {
                service.close();
            }
        };
    }

    /**
     * Подписывается на изменения папки. Возвращается сразу: регистрация идёт отдельно, и её исход подписчик узнаёт
     * по уведомлениям — {@link Listener#onWatching}, {@link Listener#onLost} или {@link Listener#onBroken}. На мёртвом
     * общем наблюдении {@link Listener#onBroken} вызывается сразу, на потоке вызывающего; на закрытом уведомлений нет.
     *
     * @param folder   папка
     * @param kinds    виды событий, которые нужны подписчику; {@code OVERFLOW} приходит всегда
     * @param listener подписчик; вызывается с MDC вызывающего
     * @return подписка; её закрытие снимает подписчика, а с последним — и наблюдение за папкой
     */
    public Subscription subscribe(Path folder, Set<WatchEvent.Kind<Path>> kinds, Listener listener) {
        Objects.requireNonNull(folder, "folder must not be null");
        Objects.requireNonNull(kinds, "kinds must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        Sub sub = new Sub(folder.toAbsolutePath().normalize(), Set.copyOf(kinds), listener, MDC.getCopyOfContextMap());
        Throwable broken;
        lock.lock();
        try {
            if (closed) {
                sub.state = State.CLOSED;
                return sub;
            }
            broken = brokenCause;
            if (broken == null) {
                pending.add(sub);
            } else {
                sub.state = State.LOST;
            }
        } finally {
            lock.unlock();
        }
        if (broken != null) {
            notify(sub, l -> l.onBroken(broken));
            return sub;
        }
        registrations.add(() -> attach(sub));
        timeouts.execute(() -> registrationTimedOut(sub));
        return sub;
    }

    /**
     * Закрывает наблюдение. Новых уведомлений подписчики не получают, а начатое на другом потоке может закончиться
     * после возврата: обработчиков закрытие не ждёт. Ждёт закрытия {@code WatchService} не дольше 5 с: поток JDK,
     * повисший на недоступной сетевой папке, не должен держать остановку менеджера.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            dropAll(State.CLOSED); // those an event being delivered has not reached yet do not get it
        } finally {
            lock.unlock();
        }
        if (registrar != null) {
            registrar.interrupt();
        }
        if (dispatcher != null) {
            dispatcher.interrupt();
        }
        if (watch != null) {
            closeWithin(watch);
        }
    }

    private static void closeWithin(Watch watch) {
        Thread closer = Thread.ofVirtual().name("folder-watch-close").start(() -> {
            try {
                watch.close();
            } catch (IOException | RuntimeException e) {
                logger.warn("Closing the folder watch failed: {}", e.toString());
            }
        });
        try {
            if (!closer.join(TIMEOUT)) {
                logger.warn("Closing the folder watch did not finish within {} s: its thread may be stuck on an "
                        + "unresponsive network share. Stopping goes on without waiting for it.", TIMEOUT.toSeconds());
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    // --- registration: one at a time, on the registrar thread ---

    private void runRegistrar() {
        while (true) {
            Runnable next;
            try {
                next = registrations.take();
            } catch (InterruptedException _) {
                return; // only close() interrupts it
            }
            try {
                next.run();
            } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - one failed step must not stop the others
                logger.error("A folder watch registration step failed", e);
            }
        }
    }

    private void attach(Sub sub) {
        Set<WatchEvent.Kind<Path>> kinds = new HashSet<>(sub.kinds);
        lock.lock();
        try {
            if (sub.state != State.PENDING || !alive()) {
                return;
            }
            Folder existing = folderAt(sub.path);
            if (existing != null) {
                kinds.addAll(existing.kinds);
            }
        } finally {
            lock.unlock();
        }

        WatchKey key = registerOrLose(sub.path, kinds, reason -> lose(sub, reason));
        if (key == null) {
            return;
        }

        boolean attached;
        boolean orphan;
        lock.lock();
        try {
            Folder folder = folders.get(key);
            attached = sub.state == State.PENDING && alive();
            if (attached) {
                if (folder == null) {
                    folder = new Folder(key);
                    folders.put(key, folder);
                }
                folder.paths.add(sub.path);
                folder.kinds.addAll(kinds);
                folder.subscribers.add(sub);
                keysByPath.put(sub.path, key);
                pending.remove(sub);
                sub.folder = folder;
                sub.state = State.ATTACHED;
                orphan = false;
            } else {
                orphan = folder == null; // the subscriber is gone: a key nobody else uses is cancelled
            }
        } finally {
            lock.unlock();
        }
        if (attached) {
            notifyAttached(sub, Listener::onWatching);
        } else if (orphan) {
            cancelQuietly(key);
        }
    }

    /**
     * Регистрирует папку; сбой сразу сообщается {@code lose} со своей причиной, а не таймаутом через 5 с.
     *
     * @return ключ; {@code null} — регистрация не удалась. {@link Error} после {@code lose} пробрасывается: поток
     *         регистраций пишет его со стектрейсом
     */
    private @Nullable WatchKey registerOrLose(Path folder, Set<WatchEvent.Kind<Path>> kinds, Consumer<String> lose) {
        try {
            return registerCovering(folder, kinds);
        } catch (IOException | RuntimeException e) {
            lose.accept(e.toString());
            return null;
        } catch (Error e) { // NOSONAR java:S1181 - reported to the subscribers, then rethrown
            lose.accept(e.toString());
            throw e;
        }
    }

    /**
     * Регистрирует папку так, чтобы ключ покрыл виды всех своих подписчиков: та же папка по другому пути (на Linux
     * ключ ищется по inode) возвращает прежний ключ, и регистрация меньшим набором урезала бы чужие виды.
     */
    private WatchKey registerCovering(Path folder, Set<WatchEvent.Kind<Path>> kinds) throws IOException {
        while (true) {
            WatchKey key = watch().register(folder, kinds);
            lock.lock();
            try {
                Folder existing = folders.get(key);
                if (existing == null || kinds.containsAll(existing.kinds)) {
                    return key;
                }
                kinds.addAll(existing.kinds);
            } finally {
                lock.unlock();
            }
        }
    }

    private void registrationTimedOut(Sub sub) {
        if (!losePending(sub)) {
            return;
        }
        runWithMdc(sub.mdc, () -> logger.warn("Registering the folder {} with the folder watch did not finish within "
                + "{} s: its thread may be stuck on an unresponsive network share, which delays every watched "
                + "folder.", sub.path, TIMEOUT.toSeconds()));
        notify(sub, l -> l.onLost(REGISTRATION_TIMED_OUT));
    }

    private void lose(Sub sub, String reason) {
        if (losePending(sub)) {
            notify(sub, l -> l.onLost(reason));
        }
    }

    /** Подписка, ещё ждущая регистрации, становится потерянной; {@code false} — она уже не ждёт. */
    private boolean losePending(Sub sub) {
        lock.lock();
        try {
            if (sub.state != State.PENDING || closed) {
                return false;
            }
            sub.state = State.LOST;
            pending.remove(sub);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void unsubscribe(Sub sub) {
        WatchKey unused = null;
        lock.lock();
        try {
            if (sub.state == State.ATTACHED) {
                Folder folder = sub.folder;
                folder.subscribers.remove(sub);
                if (folder.subscribers.isEmpty() && folders.get(folder.key) == folder) {
                    forget(folder);
                    unused = folder.key;
                }
            }
            pending.remove(sub);
            sub.state = State.CLOSED;
            if (unused != null && alive()) {
                WatchKey key = unused;
                registrations.add(() -> cancelIfUnused(key));
            }
        } finally {
            lock.unlock();
        }
    }

    /** Отменяет ключ, если его так и не взял новый подписчик, пока отмена ждала своей очереди. */
    private void cancelIfUnused(WatchKey key) {
        lock.lock();
        try {
            if (folders.containsKey(key)) {
                return;
            }
        } finally {
            lock.unlock();
        }
        cancelQuietly(key);
    }

    /**
     * Перерегистрирует папку после {@code OVERFLOW}: отменяет ключ, регистрирует папку заново и только потом отдаёт
     * события подписчикам. Если прежняя папка уже потеряна, а несброшенный ключ успела занять новая папка, ключ
     * всё равно отменяется и новая папка перерегистрируется под свежим ключом, чтобы не остаться в {@code SIGNALLED}.
     */
    private void reregister(Overflow overflow) {
        Folder targetFolder = null;
        boolean cancelOnly = false;
        Path folderPath = null;
        Set<WatchEvent.Kind<Path>> kinds = null;
        boolean deliverEvents = false;
        lock.lock();
        try {
            if (overflow.isCurrent()) {
                targetFolder = overflow.folder;
                deliverEvents = true;
            } else if (alive()) {
                Folder occupant = folders.get(overflow.key);
                if (occupant == null) {
                    // Lost before its turn came: the key, never reset, stays signalled, and registering the folder
                    // again would return it — watched, yet never handed out again.
                    cancelOnly = true;
                } else {
                    // A new attach() reused the still-signalled key after the previous folder left: cancel and
                    // re-register the occupant under a fresh key so it does not stay permanently silent.
                    targetFolder = occupant;
                }
            }
            if (targetFolder != null) {
                folderPath = activePathOf(targetFolder);
                kinds = new HashSet<>(targetFolder.kinds);
            }
        } finally {
            lock.unlock();
        }
        if (targetFolder == null) {
            if (cancelOnly) {
                cancelQuietly(overflow.key);
            }
            return;
        }
        cancelQuietly(overflow.key);

        Folder reRegistered = targetFolder;
        Consumer<String> onFail = deliverEvents
                ? reason -> loseFolder(overflow, reason)
                : reason -> loseFolder(reRegistered, reason);
        WatchKey key = registerOrLose(folderPath, kinds, onFail);
        if (key == null) {
            return;
        }

        List<Sub> subscribers;
        boolean orphan = false;
        lock.lock();
        try {
            boolean stillTarget = deliverEvents
                    ? overflow.isCurrent()
                    : alive() && folders.get(overflow.key) == reRegistered;
            if (stillTarget) {
                if (deliverEvents) {
                    overflow.done = true;
                }
                folders.remove(overflow.key);
                Folder target = folders.get(key);
                if (target == null) {
                    reRegistered.key = key;
                    folders.put(key, reRegistered);
                    target = reRegistered;
                } else {
                    target.paths.addAll(reRegistered.paths);
                    target.kinds.addAll(reRegistered.kinds);
                    for (Sub sub : reRegistered.subscribers) {
                        sub.folder = target;
                        target.subscribers.add(sub);
                    }
                }
                for (Path path : target.paths) {
                    keysByPath.put(path, key);
                }
                subscribers = deliverEvents ? List.copyOf(reRegistered.subscribers) : List.of();
            } else {
                subscribers = List.of();
                orphan = !folders.containsKey(key);
            }
        } finally {
            lock.unlock();
        }
        if (orphan) {
            cancelQuietly(key);
        }
        if (!subscribers.isEmpty()) {
            deliver(subscribers, overflow.events);
        }
    }

    private static Path activePathOf(Folder folder) {
        if (!folder.subscribers.isEmpty()) {
            return folder.subscribers.iterator().next().path;
        }
        return folder.paths.iterator().next();
    }

    private void reregistrationTimedOut(Overflow overflow) {
        Path folderPath;
        List<Sub> lost;
        lock.lock();
        try {
            if (!overflow.isCurrent()) {
                return;
            }
            overflow.done = true;
            folderPath = activePathOf(overflow.folder);
            lost = detach(overflow.folder);
        } finally {
            lock.unlock();
        }
        logger.warn("Re-registering the folder {} after an overflow did not finish within {} s: its thread may be "
                + "stuck on an unresponsive network share, which delays every watched folder.",
                folderPath, TIMEOUT.toSeconds());
        String reason = "re-registering the folder after an overflow did not finish within "
                + TIMEOUT.toSeconds() + " s";
        for (Sub sub : lost) {
            notify(sub, l -> l.onLost(reason));
        }
    }

    private void loseFolder(Overflow overflow, String reason) {
        List<Sub> lost;
        lock.lock();
        try {
            if (!overflow.isCurrent()) {
                return;
            }
            overflow.done = true;
            lost = detach(overflow.folder);
        } finally {
            lock.unlock();
        }
        for (Sub sub : lost) {
            notify(sub, l -> l.onLost(reason));
        }
    }

    private void loseFolder(Folder folder, String reason) {
        List<Sub> lost;
        lock.lock();
        try {
            if (!alive() || folders.get(folder.key) != folder) {
                return;
            }
            lost = detach(folder);
        } finally {
            lock.unlock();
        }
        for (Sub sub : lost) {
            notify(sub, l -> l.onLost(reason));
        }
    }

    private static void cancelQuietly(WatchKey key) {
        try {
            key.cancel();
        } catch (RuntimeException e) { // a closed watch service throws ClosedWatchServiceException
            logger.debug("Cancelling a folder watch key failed: {}", e.toString());
        }
    }

    // --- dispatch: on the folder-watch thread ---

    private void runDispatcher(Watch source) {
        Throwable failure;
        try {
            while (true) {
                dispatch(source.take());
            }
        } catch (InterruptedException e) {
            failure = e; // close() interrupts it too, and is told apart by its flag
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - death is reported below; ClosedWatchServiceException too
            failure = e;
        }
        die(failure);
    }

    private void dispatch(WatchKey key) {
        List<WatchEvent<?>> events = key.pollEvents();
        Folder folder;
        List<Sub> subscribers;
        lock.lock();
        try {
            folder = folders.get(key);
            subscribers = folder == null ? List.of() : List.copyOf(folder.subscribers);
            if (folder != null && events.stream().anyMatch(e -> e.kind() == StandardWatchEventKinds.OVERFLOW)) {
                Overflow overflow = new Overflow(key, folder, events);
                registrations.add(() -> reregister(overflow));
                timeouts.execute(() -> reregistrationTimedOut(overflow));
                return; // no reset: the key is cancelled and the folder registered anew
            }
        } finally {
            lock.unlock();
        }
        if (folder == null) {
            // Cancelled already, or registered a moment ago and not attached yet: its events have no subscriber.
            key.reset();
            return;
        }

        deliver(subscribers, events);

        if (!key.reset()) {
            List<Sub> lost;
            lock.lock();
            try {
                lost = folders.get(key) == folder ? detach(folder) : List.of();
            } finally {
                lock.unlock();
            }
            for (Sub sub : lost) {
                notify(sub, l -> l.onLost(INVALID_KEY));
            }
        }
    }

    private void die(Throwable cause) {
        List<Sub> subscribers;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            brokenCause = cause;
            subscribers = dropAll(State.LOST);
        } finally {
            lock.unlock();
        }
        logger.error("The folder watch stopped unexpectedly. " + WITHOUT_THE_WATCH, cause);
        for (Sub sub : subscribers) {
            notify(sub, l -> l.onBroken(cause));
        }
    }

    private static void deliver(List<Sub> subscribers, List<WatchEvent<?>> events) {
        for (Sub sub : subscribers) {
            List<WatchEvent<?>> wanted = events.stream()
                    .filter(e -> e.kind() == StandardWatchEventKinds.OVERFLOW || sub.kinds.contains(e.kind()))
                    .toList();
            if (!wanted.isEmpty()) {
                notifyAttached(sub, l -> l.onEvents(wanted));
            }
        }
    }

    private static void notifyAttached(Sub sub, Consumer<Listener> call) {
        if (sub.state != State.ATTACHED) {
            return;
        }
        invokeListener(sub, call);
    }

    private static void notify(Sub sub, Consumer<Listener> call) {
        if (sub.state == State.CLOSED) {
            return;
        }
        invokeListener(sub, call);
    }

    private static void invokeListener(Sub sub, Consumer<Listener> call) {
        runWithMdc(sub.mdc, () -> {
            try {
                call.accept(sub.listener);
            } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - one listener must not deprive the others
                logger.error("Handling a change in the watched folder {} failed", sub.path, e);
            }
        });
    }

    private static void runWithMdc(@Nullable Map<String, String> mdc, Runnable task) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        setMdc(mdc);
        try {
            task.run();
        } finally {
            setMdc(previous);
        }
    }

    private static void setMdc(@Nullable Map<String, String> mdc) {
        if (mdc == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(mdc);
        }
    }

    // --- state helpers, under the lock ---

    private boolean alive() {
        return !closed && brokenCause == null;
    }

    private Watch watch() {
        if (watch == null) {
            throw new IllegalStateException("the folder watch was not created");
        }
        return watch;
    }

    private @Nullable Folder folderAt(Path path) {
        WatchKey key = keysByPath.get(path);
        return key == null ? null : folders.get(key);
    }

    private void forget(Folder folder) {
        folders.remove(folder.key);
        for (Path path : folder.paths) {
            keysByPath.remove(path, folder.key);
        }
    }

    /** Снимает все подписки разом: закрытие и гибель наблюдения. */
    private List<Sub> dropAll(State state) {
        List<Sub> subscribers = new ArrayList<>();
        for (Folder folder : folders.values()) {
            subscribers.addAll(folder.subscribers);
        }
        subscribers.addAll(pending);
        for (Sub sub : subscribers) {
            sub.state = state;
        }
        folders.clear();
        keysByPath.clear();
        pending.clear();
        return subscribers;
    }

    private List<Sub> detach(Folder folder) {
        forget(folder);
        List<Sub> subscribers = List.copyOf(folder.subscribers);
        for (Sub sub : subscribers) {
            sub.state = State.LOST;
            sub.folder = null;
        }
        folder.subscribers.clear();
        return subscribers;
    }

    /** Папка под одним ключом: пути, которыми её регистрировали, объединение видов, подписчики. Под {@link #lock}. */
    private static final class Folder {
        WatchKey key;
        final Set<Path> paths = new LinkedHashSet<>();
        final Set<WatchEvent.Kind<Path>> kinds = new HashSet<>();
        final Set<Sub> subscribers = new LinkedHashSet<>();

        Folder(WatchKey key) {
            this.key = key;
        }
    }

    /** Перерегистрация папки после {@code OVERFLOW}. Под {@link #lock}. */
    private final class Overflow {
        final WatchKey key;
        final Folder folder;
        final List<WatchEvent<?>> events;
        boolean done;

        Overflow(WatchKey key, Folder folder, List<WatchEvent<?>> events) {
            this.key = key;
            this.folder = folder;
            this.events = events;
        }

        /** Перерегистрация ещё нужна: не завершилась, папка под прежним ключом, наблюдение живо. */
        boolean isCurrent() {
            return !done && folders.get(key) == folder && alive();
        }
    }

    private final class Sub implements Subscription {
        final Path path;
        final Set<WatchEvent.Kind<Path>> kinds;
        final Listener listener;
        final @Nullable Map<String, String> mdc;
        /**
         * Пишется под {@link #lock}; без замка читается только {@code CLOSED} — после него уведомления не начинаются.
         */
        volatile State state = State.PENDING;
        /** Папка, к которой подписка присоединена. Под {@link #lock}. */
        @Nullable Folder folder;

        Sub(Path path, Set<WatchEvent.Kind<Path>> kinds, Listener listener, @Nullable Map<String, String> mdc) {
            this.path = path;
            this.kinds = kinds;
            this.listener = listener;
            this.mdc = mdc;
        }

        @Override
        public void close() {
            unsubscribe(this);
        }
    }
}
