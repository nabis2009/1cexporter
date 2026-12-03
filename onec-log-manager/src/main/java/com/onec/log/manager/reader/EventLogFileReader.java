package com.onec.log.manager.reader;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventLogConverter;
import com.onec.log.converter.EventPresentationMapper;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.EventLogReaderTimeoutException;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import com.onec.log.parser.reader.ParserMetrics;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Paths;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Читает журнал информационной базы: файлы {@code .lgp} папки по порядку имён, со справочником {@code .lgf}.
 *
 * <p>В живом режиме читатель подписывается на папку журнала через общее наблюдение за папками
 * ({@link FolderWatchHub}): изменение {@code .lgp} или {@code OVERFLOW} будит ожидание новых событий. Наблюдение —
 * оптимизация задержки, а не условие чтения: без него новые события берутся опросом раз в {@code readingTimeout}, и
 * ничего не теряется.
 */
public class EventLogFileReader implements Closeable {

    private static final Logger logger = LoggerFactory.getLogger(EventLogFileReader.class);

    private static final Set<WatchEvent.Kind<Path>> WATCHED_KINDS =
            Set.of(StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);

    private final EventLogReaderSettings settings;
    /** Общее наблюдение менеджера; {@code null} — читатель заводит своё и закрывает его вместе с собой. */
    private final @Nullable FolderWatchHub sharedFolderWatch;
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
    private final AtomicReference<LgpReader> lgpReader = new AtomicReference<>();
    /** Подписка на папку журнала; ставится один раз, на потоке чтения. Под {@link #readerLock}. */
    private @Nullable FolderWatchHub.Subscription folderSubscription;
    /** Своё общее наблюдение, если менеджер своего не дал. Под {@link #readerLock}. */
    private @Nullable FolderWatchHub ownFolderWatch;
    /** Подписка уже ставилась: потерянная не ставится заново, чтение идёт опросом. */
    private boolean watchStarted;

    /** How long to wait between drain rounds; short enough to be invisible, long enough not to spin. */
    private static final long DRAIN_POLL_SLICE_MS = 50L;

    /**
     * Rotation state. Confined to the reading thread: {@link #readNextEventLogItem} is the only
     * entry point that touches it, and it is single-threaded per exporter by construction.
     */
    private @Nullable File pendingRotationTarget;
    private long drainDeadlineNanos;
    private int drainedEvents;

    /**
     * Paths of {@code .lgp} files that legitimately sit behind the current one: everything present
     * in the folder when the selector first scanned it (history kept by retention, files already
     * read before a resume) plus every file this reader has finished with. A file with a smaller
     * name that is <em>not</em> in this set appeared after the export started — that is the anomaly
     * (an archive restored into a live folder) worth a WARN; warning about the normal history would
     * bury the signal in noise. Also dedups the WARN: a path is logged at most once.
     */
    private final Set<String> knownOlderFiles = ConcurrentHashMap.newKeySet();

    /** Set after the first folder scan with an open reader has grandfathered the existing history. */
    private boolean olderFilesBaselined;

    /**
     * Читатель со своим общим наблюдением за папками: заводится при первом чтении в живом режиме и закрывается вместе
     * с читателем.
     *
     * @apiNote Exposed for tests only; production always supplies converter/metrics via the full constructor.
     */
    public EventLogFileReader(EventLogReaderSettings settings) {
        this(settings, null, null, null, null);
    }

    /**
     * Creates an event log file reader with all optional dependencies and its own folder watch, created on the first
     * read in live mode and closed with the reader.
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
        this(settings, converter, parserMetrics, converterMetrics, presentationMapper, null);
    }

    /**
     * Creates an event log file reader that watches its folder through a shared folder watch.
     *
     * @param settings reader configuration
     * @param converter optional external converter for AST-to-domain conversion
     * @param parserMetrics optional parser metrics for instrumentation
     * @param converterMetrics optional converter metrics for instrumentation
     * @param presentationMapper optional shared presentation mapper to avoid redundant resource loading
     * @param folderWatch the process-wide folder watch, owned by the caller; {@code null} — the reader creates its
     *                    own and closes it with itself
     */
    public EventLogFileReader(EventLogReaderSettings settings, @Nullable EventLogConverter converter,
                              @Nullable ParserMetrics parserMetrics,
                              @Nullable ConverterMetrics converterMetrics,
                              @Nullable EventPresentationMapper presentationMapper,
                              @Nullable FolderWatchHub folderWatch) {
        this(settings, converter, parserMetrics, converterMetrics, presentationMapper, folderWatch, null, null);
    }

    /** @apiNote Exposed for tests only: lets tests wrap LgfReader and LgpReader during construction. */
    EventLogFileReader(EventLogReaderSettings settings,
                       @Nullable Supplier<LgfReader> lgfFactory,
                       @Nullable Function<String, LgpReader> lgpFactory) {
        this(settings, null, null, null, null, null, lgfFactory, lgpFactory);
    }

    private EventLogFileReader(EventLogReaderSettings settings, @Nullable EventLogConverter converter,
                               @Nullable ParserMetrics parserMetrics,
                               @Nullable ConverterMetrics converterMetrics,
                               @Nullable EventPresentationMapper presentationMapper,
                               @Nullable FolderWatchHub folderWatch,
                               @Nullable Supplier<LgfReader> lgfFactory,
                               @Nullable Function<String, LgpReader> lgpFactory) {
        this.settings = settings;
        this.sharedFolderWatch = folderWatch;
        this.converter = converter;
        this.presentationMapper = presentationMapper;
        this.parserMetrics = parserMetrics != null ? parserMetrics : ParserMetrics.NOOP;
        this.converterMetrics = converterMetrics != null ? converterMetrics : ConverterMetrics.NOOP;

        LgfReader lgf = null;
        LgpReader reader = null;
        try {
            lgf = lgfFactory != null
                    ? lgfFactory.get()
                    : new LgfReader(new File(settings.getLogFolder(), "1Cv8.lgf").getPath(),
                            settings.getLgfCacheMaxSize(),
                            java.time.Duration.ofSeconds(settings.getLgfCacheTtlSec()),
                            this.parserMetrics);
            lgf.setPosition(settings.getLgfStartPosition(), CancellationToken.NONE);
            this.lgfReader.set(lgf);

            if (settings.getLgpFileName() != null && !settings.getLgpFileName().isEmpty()) {
                String file = new File(settings.getLogFolder(), settings.getLgpFileName()).getPath();

                reader = lgpFactory != null ? lgpFactory.apply(file) : createLgpReader(file);
                reader.setPosition(settings.getLgpStartPosition());
                this.lgpReader.set(reader);
            }
        } catch (Throwable t) { // NOSONAR java:S1181 - close opened readers before propagating any constructor failure (#155)
            closeOnInitFailure(reader, t);
            closeOnInitFailure(lgf, t);
            this.lgpReader.set(null);
            this.lgfReader.set(null);
            throw t;
        }
    }

    private static void closeOnInitFailure(@Nullable AutoCloseable resource, Throwable primary) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Throwable suppressed) { // NOSONAR java:S1181 - keep the original constructor failure on top
            primary.addSuppressed(suppressed);
        }
    }

    /**
     * Имя текущего читаемого {@code .lgp}.
     *
     * @return {@code null}, пока файл не выбран — до первого чтения и после того, как читатель
     *         отпустил закрытый файл. Единственный вызывающий,
     *         {@code EventLogExporter.checkFileChange}, эту ветку уже обрабатывает.
     */
    @Nullable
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

        initializeReaderAndWatch();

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

    private void initializeReaderAndWatch() {
        if (lgpReader.get() == null) {
            File first = findNextLgpFile();
            if (first != null) {
                switchTo(first);
            }
        }

        if (settings.isLiveMode() && !watchStarted) {
            watchStarted = true;
            watchLogFolder();
        }
    }

    private EventLogItem processItem(EventLogItem item) {
        if (pendingRotationTarget != null) {
            drainedEvents++;
        }
        long newItemId = settings.getItemId().incrementAndGet();
        return item.withId(newItemId);
    }

    /**
     * Decides what to do after the current reader returned {@code null}.
     *
     * <p>The rotation drain lives here. When a newer {@code .lgp} shows up, the old one is not
     * abandoned on the spot: 1C keeps appending to it for a while after creating the successor, and
     * a {@code null} only means "nothing readable right now". Switching immediately drops whatever
     * lands in that window, and the reader never comes back — the tail is gone for good.
     *
     * <p>The candidate is captured once, at the start of the drain, and the switch goes to that file
     * even if the deadline expires. This is about determinism and cost rather than correctness: it
     * pins the target against retention removing it or a newer file appearing mid-drain, keeps the
     * WARN naming the file that was actually found, and avoids re-listing the directory on every
     * round — at a 50 ms slice and a 2 s deadline that is up to forty listings per rotation.
     *
     * @return {@code true} to keep reading, {@code false} to end the session
     */
    private boolean tryAdvanceReaderOrWait(com.onec.log.core.CancellationToken cancellationToken) {
        LgpReader currentReader = lgpReader.get();
        if (currentReader == null) {
            File next = findNextLgpFile();
            if (next != null) {
                switchTo(next);
                return true;
            }
            return settings.isLiveMode() && waitForLiveUpdates(cancellationToken);
        }

        if (pendingRotationTarget == null) {
            File next = findNextLgpFile();
            if (next == null) {
                if (reopenIfReplaced(currentReader)) {
                    return true;
                }
                return settings.isLiveMode() ? waitForLiveUpdates(cancellationToken) : false;
            }
            pendingRotationTarget = next;
            drainDeadlineNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(settings.getRotationDrainTimeoutMs());
            drainedEvents = 0;
        }

        if (currentReader.isAtCleanEndOfStream()) {
            completeRotation(currentReader, false);
            return true;
        }
        if (System.nanoTime() - drainDeadlineNanos >= 0) {
            completeRotation(currentReader, true);
            return true;
        }

        // Give the old file a moment to receive its tail. Without this the caller's loop spins
        // read -> null -> here -> read for the whole drain window, on every rotation of every info
        // base. The signal machinery already exists; only its timeout contract differs — see below.
        return awaitDrainSlice(cancellationToken);
    }

    /**
     * Открывает заново {@code .lgp}, заменённый файлом с тем же именем.
     *
     * <p>Следующий файл выбирается только вперёд по имени ({@link #findNextLgpFile()}), и файл, подложенный
     * под имя текущего, иначе не читался бы никогда: читатель держит дескриптор прежнего файла. Замену
     * выдаёт ключ файла ({@link LgpReader#isReplaced()}: у пути он другой, чем у открытого файла). Проверка —
     * когда более нового файла нет, а прежний дочитан до чистого конца: его хвост не теряется. Новый файл
     * читается с начала; события, которые он делит с прежним, уходят дважды. Монотонность курсора держится на
     * id события, а не на позиции, и возврат позиции ей не мешает.
     *
     * <p>Пути нет — файл удалён без замены: он дочитан, дальше — следующий по имени. Ключа нет у открытого
     * файла или у пути (Windows, где читаемый файл не заменить), или атрибуты пути не прочитались — проверки
     * нет.
     *
     * @return {@code true}, когда файл открыт заново
     */
    private boolean reopenIfReplaced(LgpReader currentReader) {
        if (!currentReader.isReplaced()) {
            return false;
        }
        logger.warn("The .lgp file '{}' was replaced by another file with the same name. Reading the new file "
                + "from the start: events it shares with the replaced one are exported twice.",
                currentReader.getLgpFileName());
        switchTo(new File(currentReader.getLgpPath()));
        return true;
    }

    private void completeRotation(LgpReader currentReader, boolean deadlineExpired) {
        File target = pendingRotationTarget;
        if (deadlineExpired) {
            logger.warn("Old .lgp '{}' is still being written {}ms after '{}' appeared; switching anyway "
                            + "({} event(s) drained). Events appended to the old file from now on are lost.",
                    currentReader.getLgpFileName(),
                    settings.getRotationDrainTimeoutMs(), target.getName(), drainedEvents);
            parserMetrics.recordRotationForced(currentReader.getLgpFileName());
        } else if (drainedEvents > 0) {
            logger.debug("Drained {} trailing event(s) from '{}' before switching to '{}'",
                    drainedEvents, currentReader.getLgpFileName(), target.getName());
        }
        pendingRotationTarget = null;
        drainedEvents = 0;
        switchTo(target);
    }

    /**
     * Waits a short slice for the watcher signal, treating a timeout as "nothing arrived, carry on".
     *
     * <p>{@link #waitForSignal} throws {@link TimeoutException} when the slice elapses, and its only
     * other caller ({@link #waitForLiveUpdates}) turns that into an
     * {@code EventLogReaderTimeoutException} — an aborted read session. That contract is right there
     * and wrong here: a quiet 50 ms during a drain is the normal case, and letting it propagate would
     * kill the exporter on every rotation.
     *
     * <p>The pending signal is consumed first. At rotation time it is almost always raised — the
     * watcher sets it for the new file's creation and for every append to the old one — and
     * {@link #waitForSignal} returns immediately while it stays set, which would turn this slice
     * into a no-op and the drain into a busy-spin. Consuming it is safe: every drain round re-reads
     * the old file anyway, and the rotation target is already captured, so no wake-up is lost.
     *
     * @return {@code false} when the thread was interrupted — the session is ending, so stop the
     *         drain instead of spinning until the deadline and force-switching on the way out
     */
    private boolean awaitDrainSlice(com.onec.log.core.CancellationToken cancellationToken) {
        resetSignal();
        try {
            waitForSignal(cancellationToken, DRAIN_POLL_SLICE_MS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException _) {
            // Expected: no new data within the slice. Keep draining until EOF or the deadline.
        }
        return true;
    }

    private boolean waitForLiveUpdates(com.onec.log.core.CancellationToken cancellationToken) {
        resetSignal();
        try {
            waitForSignal(cancellationToken, settings.getReadingTimeoutMs());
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

    /**
     * Finds the next {@code .lgp} to read, without touching the current reader.
     *
     * <p><strong>Forward-only once a file is open.</strong> With a live reader the candidate is the
     * smallest file name strictly greater than the current one; {@code lastModified} takes part only
     * in the very first selection, where there is nothing to compare against. 1C names {@code .lgp}
     * files after the period they cover with a fixed width, so lexicographic order is chronological
     * order.
     *
     * <p>Selecting by {@code lastModified} with a live reader produced a ping-pong: once 1C appended
     * to C1 after the switch to C2, {@code C1.lastModified > C2.lastModified} again, C1 sorts first
     * by name, and {@link #switchTo} reopens it with {@code startOffset = 0} — the whole file is
     * re-read, then C2, then C1 again for as long as both keep growing. No data is lost
     * (at-least-once), but the duplicate stream gets fresh increasing ids, so the cursor's
     * monotonicity guard cannot filter it and the persisted position keeps jumping back by
     * {@code (fileName, endPosition)}.
     *
     * <p>The cost is that a file appearing later with a smaller name is skipped — an operator
     * restoring an archived {@code .lgp} into a live folder, essentially. Skipping is the better
     * trade against re-reading from zero, but it is not silent: it is logged once per file, because
     * dropping an entire journal file quietly is exactly the class of defect this change fixes.
     * Only genuinely new arrivals are logged — the history already in the folder (retention,
     * files read before a resume, files this reader finished with) is tracked in
     * {@link #knownOlderFiles} and skipped quietly, since skipping it is the correct steady state.
     */
    private @Nullable File findNextLgpFile() {
        readerLock.lock();
        try {
            LgpReader currentReader = lgpReader.get();

            File folder = new File(settings.getLogFolder());
            File[] filesArr = folder.listFiles((d, name) -> name.toLowerCase(Locale.ROOT).endsWith(".lgp"));
            if (filesArr == null) {
                return null;
            }

            List<File> files = Arrays.asList(filesArr);
            files.sort(Comparator.comparing(File::getName).thenComparingLong(File::lastModified));

            return currentReader == null
                    ? findFirstByModificationTime(files)
                    : findFirstAfter(files, currentReader);
        } finally {
            readerLock.unlock();
        }
    }

    /** Initial selection: nothing is open yet, so {@code skipEventsBeforeDate} is the only bound. */
    private @Nullable File findFirstByModificationTime(List<File> files) {
        long threshold = Long.MIN_VALUE;
        if (settings.getSkipEventsBeforeDate() != null) {
            threshold = settings.getSkipEventsBeforeDate()
                    .atZone(settings.getTimeZone()).toInstant().toEpochMilli() - 1000;
        }
        for (File f : files) {
            if (f.lastModified() > threshold) {
                return f;
            }
        }
        return null;
    }

    /** Forward-only selection by name; see {@link #findNextLgpFile()}. */
    private @Nullable File findFirstAfter(List<File> files, LgpReader currentReader) {
        String currentName = currentReader.getLgpFileName();
        File next = null;
        for (File f : files) {
            int order = f.getName().compareTo(currentName);
            if (order > 0) {
                next = f;
                break;
            }
            // The list is sorted by name, so every older file precedes the break above and this
            // classification is complete even when a successor is found mid-list.
            if (order < 0 && knownOlderFiles.add(f.getPath()) && olderFilesBaselined) {
                logger.warn("Skipping .lgp file '{}': it appeared after the export started, but its name "
                                + "sorts before the file being read ('{}'). Reading it would mean going "
                                + "backwards and re-exporting from offset 0. If this file was restored "
                                + "from an archive, export it separately.",
                        f.getName(), currentName);
            }
        }
        olderFilesBaselined = true;
        return next;
    }

    private void switchTo(File nextFile) {
        readerLock.lock();
        try {
            LgpReader newReader = createLgpReader(nextFile.getPath());
            LgpReader oldReader = lgpReader.getAndSet(newReader);
            if (oldReader != null) {
                // The file this reader just finished with is now legitimate history, not an anomaly.
                knownOlderFiles.add(oldReader.getLgpPath());
                oldReader.close();
            }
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

    /**
     * Подписывается на папку журнала. Строки подписки называют информационную базу: общее наблюдение вызывает
     * подписчика с MDC потока чтения, запомненным здесь.
     */
    private void watchLogFolder() {
        readerLock.lock();
        try {
            if (disposedValue.get()) {
                return;
            }
            FolderWatchHub folderWatch = sharedFolderWatch;
            if (folderWatch == null) {
                ownFolderWatch = new FolderWatchHub();
                folderWatch = ownFolderWatch;
            }
            resetSignal();
            folderSubscription = folderWatch.subscribe(Paths.get(settings.getLogFolder()), WATCHED_KINDS,
                    new LogFolderListener());
        } finally {
            readerLock.unlock();
        }
    }

    /**
     * Будит читатель, когда в папке меняется {@code .lgp}, и пишет потерю наблюдения.
     *
     * <p>Потеря наблюдения сессию не роняет, и подписка заново не ставится: чтение идёт опросом, а главные причины —
     * лимит inotify, папку убрали — постоянны. Но она пишется (#139): потеря подписки и отказ создания наблюдения по
     * причине среды ({@link IOException}) — WARN одной строкой; гибель общего наблюдения и неожиданный отказ его
     * создания — ERROR одной строкой с причиной, а стектрейс уже записало общее наблюдение. Закрытие читателя — не
     * потеря.
     */
    private final class LogFolderListener implements FolderWatchHub.Listener {

        @Override
        public void onWatching() {
            notifyMonitor();
        }

        @Override
        public void onEvents(List<WatchEvent<?>> events) {
            for (WatchEvent<?> event : events) {
                // OVERFLOW — «могло измениться что угодно», и .lgp тоже.
                if (event.kind() == StandardWatchEventKinds.OVERFLOW || isLgp(event.context())) {
                    notifyMonitor();
                    return;
                }
            }
        }

        @Override
        public void onLost(String reason) {
            if (disposedValue.get()) {
                return;
            }
            logger.warn("Lost the watch on the log folder {}: {}. New events are picked up by polling once per "
                    + "readingTimeout ({} ms) instead of right away.", Paths.get(settings.getLogFolder()), reason,
                    settings.getReadingTimeoutMs());
        }

        @Override
        public void onBroken(Throwable cause) {
            if (cause instanceof IOException) {
                onLost(cause.toString()); // the folder watch could not be created: a cause of the environment
                return;
            }
            if (disposedValue.get()) {
                return;
            }
            logger.error("Watching the log folder {} broke: {}. New events are picked up by polling once per "
                    + "readingTimeout ({} ms) instead of right away.", Paths.get(settings.getLogFolder()), cause.toString(),
                    settings.getReadingTimeoutMs());
        }

        private static boolean isLgp(@Nullable Object context) {
            return context != null && context.toString().toLowerCase(Locale.ROOT).endsWith(".lgp");
        }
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

    private void stopWatching() {
        readerLock.lock();
        try {
            if (folderSubscription != null) {
                folderSubscription.close();
                folderSubscription = null;
            }
            if (ownFolderWatch != null) {
                ownFolderWatch.close();
                ownFolderWatch = null;
            }
        } finally {
            readerLock.unlock();
        }
    }

    protected void dispose(boolean disposing) {
        if (disposedValue.compareAndSet(false, true) && disposing) {
            stopWatching();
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
