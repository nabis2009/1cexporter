package com.onec.log.manager.reader;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import com.onec.log.parser.reader.ParserMetrics;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Paths;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EventLogFileReader implements Closeable {

    private static final Logger logger = LoggerFactory.getLogger(EventLogFileReader.class);

    private final EventLogReaderSettings settings;
    private final @Nullable EventLogConverter converter;
    private final @Nullable EventPresentationMapper presentationMapper;
    private final ParserMetrics parserMetrics;
    private final ConverterMetrics converterMetrics;
    private final AtomicBoolean disposedValue = new AtomicBoolean(false);
    private final AtomicReference<LgfReader> lgfReader = new AtomicReference<>();
    private final ReentrantLock signalLock = new ReentrantLock();
    private final Condition signalCondition = signalLock.newCondition();
    private boolean signalSet = false;
    private final ReentrantLock readerLock = new ReentrantLock();
    private final AtomicReference<Thread> watcherThread = new AtomicReference<>();
    private final AtomicBoolean watcherRunning = new AtomicBoolean(false);
    private final AtomicReference<LgpReader> lgpReader = new AtomicReference<>();

    /** @apiNote Exposed for tests only; production always supplies converter/metrics via the full constructor. */
    public EventLogFileReader(EventLogReaderSettings settings) {
        this(settings, null, null, null, null);
    }

    /**
     * Creates an event log file reader with all optional dependencies.
     *
     * @param settings reader configuration
     * @param converter optional external converter for AST-to-domain conversion
     * @param parserMetrics optional parser metrics for instrumentation
     * @param converterMetrics optional converter metrics for instrumentation
     * @param presentationMapper optional shared presentation mapper to avoid redundant resource loading
     */
    public EventLogFileReader(EventLogReaderSettings settings, @Nullable EventLogConverter converter,
                              @Nullable ParserMetrics parserMetrics,
                              @Nullable ConverterMetrics converterMetrics,
                              @Nullable EventPresentationMapper presentationMapper) {
        this.settings = settings;
        this.converter = converter;
        this.presentationMapper = presentationMapper;
        this.parserMetrics = parserMetrics != null ? parserMetrics : ParserMetrics.NOOP;
        this.converterMetrics = converterMetrics != null ? converterMetrics : ConverterMetrics.NOOP;

        var lgf = new LgfReader(new File(settings.getLogFolder(), "1Cv8.lgf").getPath(),
                10_000, java.time.Duration.ofHours(1), this.parserMetrics);
        lgf.setPosition(settings.getLgfStartPosition(), CancellationToken.NONE);
        this.lgfReader.set(lgf);

        if (settings.getLgpFileName() != null && !settings.getLgpFileName().isEmpty()) {
            String file = new File(settings.getLogFolder(), settings.getLgpFileName()).getPath();

            LgpReader reader = createLgpReader(file);
            reader.setPosition(settings.getLgpStartPosition());
            this.lgpReader.set(reader);
        }
    }

    public String getLgpFileName() {
        LgpReader currentReader = lgpReader.get();
        return currentReader != null ? currentReader.getLgpFileName() : null;
    }

    @Override
    public void close() {
        dispose(true);
    }

    public EventLogItem readNextEventLogItem(com.onec.log.core.CancellationToken cancellationToken) {
        if (disposedValue.get()) {
            return null;
        }

        initializeReaderAndWatcher();

        while (!cancellationToken.isCancellationRequested()) {
            LgpReader currentReader = lgpReader.get();
            if (currentReader != null) {
                EventLogItem item;
                try {
                    item = currentReader.readNextEventLogItem(cancellationToken);
                } catch (IllegalStateException _) { // Analog of ObjectDisposedException
                    lgpReader.compareAndSet(currentReader, null);
                    return null;
                }

                if (item != null) {
                    return processItem(item);
                }
            }

            if (!tryAdvanceReaderOrWait(cancellationToken)) {
                break;
            }
        }

        return null;
    }

    private void initializeReaderAndWatcher() {
        if (lgpReader.get() == null) {
            setNextLgpReader();
        }

        if (settings.isLiveMode() && watcherThread.get() == null) {
            startLgpFilesWatcher();
        }
    }

    private EventLogItem processItem(EventLogItem item) {
        long newItemId = settings.getItemId().incrementAndGet();
        return item.withId(newItemId);
    }

    private boolean tryAdvanceReaderOrWait(com.onec.log.core.CancellationToken cancellationToken) {
        if (setNextLgpReader()) {
            return true;
        }

        if (!settings.isLiveMode()) {
            return false;
        }

        return waitForLiveUpdates(cancellationToken);
    }

    private boolean waitForLiveUpdates(com.onec.log.core.CancellationToken cancellationToken) {
        resetSignal();
        try {
            waitForSignal(cancellationToken, settings.getReadingTimeout());
            resetSignal();
            return true;
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException _) {
            throw new EventLogReaderTimeoutException("Reader timed out waiting for new events");
        }
    }

    private void waitForSignal(com.onec.log.core.CancellationToken token, long timeoutMillis) throws InterruptedException, TimeoutException {
        signalLock.lock();
        try {
            // Poll in chunks so the cancellation token is re-checked even with no signal.
            long chunkNanos = TimeUnit.MILLISECONDS.toNanos(500);
            // -1 means "wait indefinitely"; MAX_VALUE never elapses in practice (~292 years).
            long remainingNanos = timeoutMillis == -1 ? Long.MAX_VALUE : TimeUnit.MILLISECONDS.toNanos(timeoutMillis);

            while (!signalSet && !token.isCancellationRequested()) {
                if (remainingNanos <= 0) {
                    throw new TimeoutException();
                }
                long slice = Math.min(remainingNanos, chunkNanos);
                long unslept = signalCondition.awaitNanos(slice);
                remainingNanos -= slice - Math.max(0L, unslept);
            }
        } finally {
            signalLock.unlock();
        }
    }

    private boolean setNextLgpReader() {
        readerLock.lock();
        try {
            long currentReaderLastWriteDateTime = Long.MIN_VALUE;
            LgpReader currentReader = lgpReader.get();

            if (currentReader != null) {
                currentReaderLastWriteDateTime = new File(currentReader.getLgpPath()).lastModified();
            } else if (settings.getSkipEventsBeforeDate() != null) {
                currentReaderLastWriteDateTime = settings.getSkipEventsBeforeDate()
                        .atZone(settings.getTimeZone()).toInstant().toEpochMilli() - 1000;
            }

            File folder = new File(settings.getLogFolder());
            File[] filesArr = folder.listFiles((d, name) -> name.toLowerCase(Locale.ROOT).endsWith(".lgp"));

            if (filesArr == null) return false;

            List<File> files = Arrays.asList(filesArr);
            files.sort(Comparator.comparing(File::getName).thenComparingLong(File::lastModified));

            File nextFile = null;
            for (File f : files) {
                if (f.lastModified() > currentReaderLastWriteDateTime &&
                        (currentReader == null || !f.getPath().equals(currentReader.getLgpPath()))) {
                    nextFile = f;
                    break;
                }
            }

            if (nextFile == null) {
                return false;
            }

            LgpReader newReader = createLgpReader(nextFile.getPath());

            LgpReader oldReader = lgpReader.getAndSet(newReader);
            if (oldReader != null) {
                oldReader.close();
            }

            return true;
        } finally {
            readerLock.unlock();
        }
    }

    private LgpReader createLgpReader(String filePath) {
        LgfReader currentLgfReader = lgfReader.get();
        if (converter != null) {
            return new LgpReader(filePath, currentLgfReader, converter, parserMetrics);
        }
        return new LgpReader(new LgpReaderConfig(filePath, settings.getTimeZone(), currentLgfReader,
                settings.getSkipEventsBeforeDate(), settings.getReferenceResolutionTimeoutSec(),
                parserMetrics, converterMetrics, presentationMapper, settings.getPoisonPositions()));
    }

    private void startLgpFilesWatcher() {
        readerLock.lock();
        try {
            Thread existingThread = watcherThread.get();
            if (existingThread != null && existingThread.isAlive()) {
                return;
            }

            resetSignal();
            watcherRunning.set(true);
            Thread thread = Thread.ofVirtual()
                    .name("lgp-watcher-" + Paths.get(settings.getLogFolder()).getFileName())
                    .unstarted(this::runWatcherLoop);

            watcherThread.set(thread);
            thread.start();
        } finally {
            readerLock.unlock();
        }
    }

    private void runWatcherLoop() {
        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            Path path = Paths.get(settings.getLogFolder());
            path.register(watchService, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);

            while (watcherRunning.get()) {
                if (!processWatchKey(watchService)) {
                    break;
                }
            }
        } catch (IOException e) {
            logger.error("Watcher loop error", e);
        }
    }

    private boolean processWatchKey(WatchService watchService) {
        WatchKey key;
        try {
            key = watchService.take();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }

        if (hasLgpChanges(key)) {
            notifyMonitor();
        }

        return key.reset();
    }

    private boolean hasLgpChanges(WatchKey key) {
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                continue;
            }
            Path changed = (Path) event.context();
            if (changed != null && changed.toString().toLowerCase(Locale.ROOT).endsWith(".lgp")) {
                return true;
            }
        }
        return false;
    }

    private void notifyMonitor() {
        signalLock.lock();
        try {
            signalSet = true;
            signalCondition.signalAll();
        } finally {
            signalLock.unlock();
        }
    }

    private void resetSignal() {
        signalLock.lock();
        try {
            signalSet = false;
        } finally {
            signalLock.unlock();
        }
    }

    protected void dispose(boolean disposing) {
        if (disposedValue.compareAndSet(false, true) && disposing) {
            watcherRunning.set(false);
            Thread thread = watcherThread.getAndSet(null);
            if (thread != null) {
                thread.interrupt();
            }
            LgfReader lgf = lgfReader.getAndSet(null);
            if (lgf != null) {
                lgf.close();
            }
            LgpReader currentLgpReader = lgpReader.getAndSet(null);
            if (currentLgpReader != null) {
                currentLgpReader.close();
            }
        }
    }
}
