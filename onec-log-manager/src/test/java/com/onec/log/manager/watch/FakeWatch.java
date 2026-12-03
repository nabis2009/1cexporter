package com.onec.log.manager.watch;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.Watchable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Подставное наблюдение для {@link FolderWatchHub}: регистрирует папки, как {@code WatchService} (повторная
 * регистрация той же папки возвращает прежний ключ, пока он валиден), а события, невалидные ключи и сбои
 * {@code take()} подаёт тест.
 */
public final class FakeWatch implements FolderWatchHub.Watch {

    /** Одна регистрация: папка, виды событий и ключ, который она вернула. */
    public record Registration(Path folder, Set<WatchEvent.Kind<Path>> kinds, FakeKey key) {}

    private static final Object CLOSED = new Object();

    private final List<Registration> registrations = new CopyOnWriteArrayList<>();
    private final Map<Path, FakeKey> keys = new ConcurrentHashMap<>();
    private final BlockingQueue<Object> signalled = new LinkedBlockingQueue<>();
    private final Map<Path, CountDownLatch> blockedRegistrations = new ConcurrentHashMap<>();
    private final Map<Path, Throwable> failingRegistrations = new ConcurrentHashMap<>();
    private final AtomicInteger closes = new AtomicInteger();
    private volatile CountDownLatch closeBlocker;
    private volatile Thread taker;

    @Override
    public WatchKey register(Path folder, Set<WatchEvent.Kind<Path>> kinds) throws IOException {
        CountDownLatch blocker = blockedRegistrations.get(folder);
        if (blocker != null) {
            awaitUninterruptibly(blocker); // как поток JDK, повисший на сетевой папке
        }
        switch (failingRegistrations.get(folder)) {
            case null -> { }
            case IOException e -> throw e;
            case RuntimeException e -> throw e;
            case Error e -> throw e;
            case Throwable e -> throw new IllegalArgumentException("a checked failure other than IOException", e);
        }
        FakeKey key = keys.compute(folder, (f, existing) -> existing != null && existing.isValid() ? existing : new FakeKey(f, signalled));
        registrations.add(new Registration(folder, Set.copyOf(kinds), key));
        return key;
    }

    @Override
    public WatchKey take() throws InterruptedException {
        taker = Thread.currentThread();
        Object next = signalled.take();
        if (next == CLOSED) {
            signalled.add(CLOSED);
            throw new ClosedWatchServiceException();
        }
        if (next instanceof RuntimeException e) {
            throw e;
        }
        if (next instanceof Error e) {
            throw e;
        }
        return (WatchKey) next;
    }

    @Override
    public void close() {
        CountDownLatch blocker = closeBlocker;
        if (blocker != null) {
            awaitUninterruptibly(blocker);
        }
        closes.incrementAndGet();
        signalled.add(CLOSED);
    }

    // --- управление из теста ---

    /** Событие {@code kind} для файла {@code name} в папке. */
    public void fire(Path folder, WatchEvent.Kind<Path> kind, String name) {
        key(folder).enqueue(new Event<>(kind, Path.of(name)));
    }

    /** Переполнение очереди событий папки. */
    public void overflow(Path folder) {
        key(folder).enqueue(new Event<>(StandardWatchEventKinds.OVERFLOW, null));
    }

    /** Ключ папки стал невалидным (папку убрали): {@code reset()} вернёт {@code false}. */
    public void invalidate(Path folder) {
        key(folder).invalidate();
    }

    /** Следующий {@code take()} бросит {@code failure}. */
    public void failTake(Throwable failure) {
        signalled.add(failure);
    }

    /** Регистрация папки ждёт, пока не откроют {@code until}, не отзываясь на прерывание. */
    public void blockRegistration(Path folder, CountDownLatch until) {
        blockedRegistrations.put(folder, until);
    }

    /** Регистрация папки, и первая, и после {@code OVERFLOW}, бросает {@code failure} ({@link IOException} или unchecked). */
    public void failRegistration(Path folder, Throwable failure) {
        failingRegistrations.put(folder, failure);
    }

    /** Закрытие ждёт, пока не откроют {@code until}, не отзываясь на прерывание. */
    public void blockClose(CountDownLatch until) {
        closeBlocker = until;
    }

    public List<Registration> registrations() {
        return List.copyOf(registrations);
    }

    public List<Registration> registrations(Path folder) {
        return registrations.stream().filter(r -> r.folder().equals(folder)).toList();
    }

    /** Текущий ключ папки; бросает, если папку не регистрировали. */
    public FakeKey key(Path folder) {
        FakeKey key = keys.get(folder);
        if (key == null) {
            throw new IllegalStateException("the folder was not registered: " + folder);
        }
        return key;
    }

    public boolean isClosed() {
        return closes.get() > 0;
    }

    /** Поток, который ждёт ключи, — поток {@code folder-watch}; {@code null}, пока он не начал ждать. */
    public Thread taker() {
        return taker;
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record Event<T>(WatchEvent.Kind<T> kind, T context) implements WatchEvent<T> {
        @Override
        public int count() {
            return 1;
        }
    }

    /** Ключ подставного наблюдения, моделирующий состояния READY и SIGNALLED из {@code WatchKey}. */
    public static final class FakeKey implements WatchKey {
        private final Path folder;
        private final BlockingQueue<Object> queue;
        private final ReentrantLock keyLock = new ReentrantLock();
        private final List<WatchEvent<?>> events = new ArrayList<>();
        private boolean signalled;
        private volatile boolean valid = true;
        private volatile boolean cancelled;

        FakeKey(Path folder, BlockingQueue<Object> queue) {
            this.folder = folder;
            this.queue = queue;
        }

        @Override
        public boolean isValid() {
            return valid;
        }

        void enqueue(WatchEvent<?> event) {
            boolean shouldSignal = false;
            keyLock.lock();
            try {
                if (!valid) {
                    return;
                }
                events.add(event);
                if (!signalled) {
                    signalled = true;
                    shouldSignal = true;
                }
            } finally {
                keyLock.unlock();
            }
            if (shouldSignal) {
                queue.add(this);
            }
        }

        void invalidate() {
            boolean shouldSignal = false;
            keyLock.lock();
            try {
                valid = false;
                if (!signalled) {
                    signalled = true;
                    shouldSignal = true;
                }
            } finally {
                keyLock.unlock();
            }
            if (shouldSignal) {
                queue.add(this);
            }
        }

        @Override
        public List<WatchEvent<?>> pollEvents() {
            keyLock.lock();
            try {
                List<WatchEvent<?>> polled = new ArrayList<>(events);
                events.clear();
                return polled;
            } finally {
                keyLock.unlock();
            }
        }

        @Override
        public boolean reset() {
            boolean shouldResignal = false;
            boolean stillValid;
            keyLock.lock();
            try {
                stillValid = valid;
                if (stillValid) {
                    if (events.isEmpty()) {
                        signalled = false;
                    } else {
                        shouldResignal = true;
                    }
                }
            } finally {
                keyLock.unlock();
            }
            if (shouldResignal) {
                queue.add(this);
            }
            return stillValid;
        }

        @Override
        public void cancel() {
            keyLock.lock();
            try {
                valid = false;
                cancelled = true;
            } finally {
                keyLock.unlock();
            }
        }

        @Override
        public Watchable watchable() {
            return folder;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public boolean hasPendingEvents() {
            keyLock.lock();
            try {
                return !events.isEmpty();
            } finally {
                keyLock.unlock();
            }
        }
    }
}
