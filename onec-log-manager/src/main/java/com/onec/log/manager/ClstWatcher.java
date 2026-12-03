package com.onec.log.manager;

import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.manager.watch.FolderWatchHub;
import com.onec.log.model.BracketsNode;
import com.onec.log.parser.BracketsParser;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Monitors a 1C cluster folder for changes to the cluster configuration file (1CV8Clst.lst).
 * Notifies registered handlers when information bases are added or removed.
 *
 * <p>This class is thread-safe. Handlers can be added from any thread, and events
 * are delivered from the internal watcher thread.
 *
 * <p>Каталог наблюдается через общее наблюдение за папками ({@link FolderWatchHub}): его обработчик только
 * подаёт сигнал, а debounce, чтение файла и рассылка идут на собственном потоке {@code ClstWatcher-<папка>}.
 *
 * <p>Сбой обработки изменения — чтения, разбора, обработчика, {@link Error} тоже — наблюдение не
 * останавливает: пишется ERROR, прежний снимок остаётся, следующее изменение файла читается заново.
 * Наблюдение умирает, если поток вышел не по {@link #close()}, перерегистрация каталога исчерпана или
 * мертво общее наблюдение — погибло или не создалось; тогда поднимается {@link #isWatcherDead()}
 * (ADR-0018, ADR-0019). Конструктор при этом не бросает: файл кластера прочитан, информационные базы
 * известны, не подхватываются только изменения.
 */
public class ClstWatcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClstWatcher.class);

    private static final String CLUSTER_FILE_NAME = "1CV8Clst.lst";
    /**
     * Помимо {@code ENTRY_MODIFY} — {@code ENTRY_CREATE} и {@code ENTRY_DELETE}: 1С и внешние инструменты
     * обновляют {@code 1CV8Clst.lst} атомарной заменой (запись во временный файл плюс rename), а такая
     * замена не порождает {@code ENTRY_MODIFY} вовсе — только create и delete.
     */
    private static final Set<WatchEvent.Kind<Path>> WATCHED_KINDS = Set.of(StandardWatchEventKinds.ENTRY_CREATE,
            StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEBOUNCE_DELAY = Duration.ofMillis(100);

    /** Сколько раз пытаться перерегистрировать каталог, прежде чем признать наблюдение мёртвым. */
    private static final int MAX_REREGISTER_ATTEMPTS = 5;
    private static final Duration REREGISTER_INITIAL_BACKOFF = Duration.ofSeconds(1);
    private static final Duration REREGISTER_MAX_BACKOFF = Duration.ofSeconds(30);

    /** Сколько раз перечитать файл, прежде чем поверить, что он действительно пуст. */
    private static final int EMPTY_READ_CONFIRMATIONS = 3;
    private static final Duration EMPTY_READ_RECHECK_DELAY = Duration.ofMillis(200);

    // Indices in the parsed 1CV8Clst.lst file structure
    private static final int INFO_BASES_NODE_INDEX = 2;
    private static final int INFO_BASE_COUNT_INDEX = 0;
    private static final int INFO_BASE_PATH_INDEX = 0;
    private static final int INFO_BASE_NAME_INDEX = 5;

    /**
     * Functional interface for handling information base addition events.
     */
    @FunctionalInterface
    public interface InfoBaseAddedHandler {
        void handle(String path, String name, String dataBaseName);
    }

    /**
     * Functional interface for handling information base deletion events.
     */
    @FunctionalInterface
    public interface InfoBaseDeletedHandler {
        void handle(String path, String name, String dataBaseName);
    }

    /**
     * Читает содержимое файла кластера.
     *
     * @apiNote Шов для тестов: в продакшене всегда {@link Files#readString(Path)}.
     */
    @FunctionalInterface
    interface ClusterFileReader {
        String read(Path clusterFile) throws IOException;
    }

    private final Path clusterFolder;
    private final Path clusterFilePath;
    private final List<TemplateItem> templates;
    private final List<Pattern> compiledPatterns;
    private final ClusterFileReader clusterFileReader;
    private final FolderWatchHub folderWatch;
    /** Своё общее наблюдение прежнего конструктора: закрывается вместе с этим объектом. */
    private final boolean ownsFolderWatch;
    private final AtomicReference<Map<String, InfoBase>> infoBases = new AtomicReference<>(Map.of());

    /** Сигналы обработчика подписки потоку наблюдения. */
    private sealed interface Signal permits Changed, Verdict {
    }

    /** Исход подписки: каталог наблюдается, подписка потеряна или общее наблюдение мертво. */
    private sealed interface Verdict extends Signal permits Watching, Lost, Broken {
    }

    private record Changed() implements Signal {
    }

    private record Watching(long generation) implements Verdict {
    }

    private record Lost(long generation, String reason) implements Verdict {
    }

    private record Broken(Throwable cause) implements Verdict {
    }

    private static final Signal CHANGED = new Changed();

    private final BlockingQueue<Signal> signals = new LinkedBlockingQueue<>();
    private volatile FolderWatchHub.@Nullable Subscription subscription;
    private volatile long subscriptionGeneration;

    /**
     * Наблюдение окончательно потеряно: перерегистрация каталога не удалась за
     * {@value #MAX_REREGISTER_ATTEMPTS} попыток, поток наблюдения вышел не по {@link #close()} или общее
     * наблюдение мертво — погибло или не создалось.
     * Читается снаружи через {@link #isWatcherDead()}, чтобы отказ был виден в health, а не только
     * в логе.
     */
    private final AtomicBoolean watcherDead = new AtomicBoolean(false);

    /**
     * Завершилось ли сбоем последнее чтение или разбор {@code 1CV8Clst.lst} (#162).
     *
     * <p>Отдельно от {@link #watcherDead}: наблюдатель жив, но из-за ошибки чтения или разбора держит
     * прежний снимок — новые и удалённые базы не подхватываются до первого успешного чтения.
     */
    private final AtomicBoolean lastReadFailed = new AtomicBoolean(false);

    /**
     * Поднимается {@link #close()} до прерывания потока: выход потока при поднятом флаге — штатная
     * остановка, любой другой — гибель наблюдения.
     */
    private volatile boolean closing;

    private final List<InfoBaseAddedHandler> addedHandlers = new CopyOnWriteArrayList<>();
    private final List<InfoBaseDeletedHandler> deletedHandlers = new CopyOnWriteArrayList<>();
    private final Thread watcherThread;

    /**
     * Creates a new ClstWatcher for the specified cluster folder, with its own folder watch closed together with it.
     *
     * @param folder    the path to the 1C cluster folder containing 1CV8Clst.lst
     * @param templates the list of template items for matching information base names
     * @throws IOException               if the cluster file cannot be read
     * @throws LogFileNotFoundException  if the 1CV8Clst.lst file does not exist
     * @throws NullPointerException      if folder or templates is null
     */
    public ClstWatcher(String folder, List<TemplateItem> templates) throws IOException {
        this(folder, templates, Files::readString, null);
    }

    /**
     * Creates a new ClstWatcher that watches the cluster folder through a shared folder watch.
     *
     * @param folder      the path to the 1C cluster folder containing 1CV8Clst.lst
     * @param templates   the list of template items for matching information base names
     * @param folderWatch the process-wide folder watch, owned by the caller; a dead one does not fail the
     *                    constructor but makes {@link #isWatcherDead()} {@code true}
     * @throws IOException               if the cluster file cannot be read
     * @throws LogFileNotFoundException  if the 1CV8Clst.lst file does not exist
     * @throws NullPointerException      if folder, templates or folderWatch is null
     */
    public ClstWatcher(String folder, List<TemplateItem> templates, FolderWatchHub folderWatch) throws IOException {
        this(folder, templates, Files::readString, Objects.requireNonNull(folderWatch, "folderWatch must not be null"));
    }

    /**
     * @apiNote Exposed for tests only: replaces reading the cluster file, to cause a failure in
     *          handling a change that a real file never causes.
     */
    ClstWatcher(String folder, List<TemplateItem> templates, ClusterFileReader clusterFileReader)
            throws IOException {
        this(folder, templates, clusterFileReader, null);
    }

    /**
     * @param folderWatch общее наблюдение; {@code null} — заводится своё и закрывается вместе с этим объектом
     */
    ClstWatcher(String folder, List<TemplateItem> templates, ClusterFileReader clusterFileReader,
                @Nullable FolderWatchHub folderWatch) throws IOException {
        Objects.requireNonNull(folder, "folder must not be null");
        Objects.requireNonNull(templates, "templates must not be null");
        this.clusterFileReader = Objects.requireNonNull(clusterFileReader, "clusterFileReader must not be null");

        this.clusterFolder = Path.of(folder);
        this.clusterFilePath = clusterFolder.resolve(CLUSTER_FILE_NAME);
        this.templates = List.copyOf(templates);
        this.compiledPatterns = this.templates.stream()
                .map(t -> {
                    try {
                        return Pattern.compile(t.getMask());
                    } catch (java.util.regex.PatternSyntaxException e) {
                        throw new ConfigurationException(
                                "Invalid regex pattern in template mask: '" + t.getMask() + "'", e);
                    }
                })
                .toList();

        if (!Files.exists(clusterFilePath)) {
            throw new LogFileNotFoundException("Couldn't find LST \"" + CLUSTER_FILE_NAME + "\" file in " + folder);
        }

        this.infoBases.set(readInfoBases());

        this.ownsFolderWatch = folderWatch == null;
        this.folderWatch = folderWatch != null ? folderWatch : new FolderWatchHub();
        // Подписка — до старта потока: на мёртвом общем наблюдении onBroken приходит прямо здесь, и
        // isWatcherDead() верен, как только конструктор вернулся.
        long initialGeneration = ++this.subscriptionGeneration;
        this.subscription = this.folderWatch.subscribe(clusterFolder, WATCHED_KINDS,
                new ClusterFolderListener(initialGeneration));
        this.watcherThread = createWatcherThread();
        try {
            this.watcherThread.start();
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - clean up subscription if thread fails to start
            closeSubscription();
            if (this.ownsFolderWatch) {
                this.folderWatch.close();
            }
            throw e;
        }
        if (!watcherDead.get()) {
            log.info("Started watching cluster folder: {}", clusterFolder);
        }
    }

    /**
     * Returns the cluster folder path being watched.
     *
     * @return absolute path to the cluster folder
     */
    public String getFolder() {
        return clusterFolder.toString();
    }

    /**
     * Returns an unmodifiable view of the current information bases.
     *
     * @return map of path to InfoBase
     */
    public Map<String, InfoBase> getInfoBases() {
        return Collections.unmodifiableMap(infoBases.get());
    }

    /**
     * Registers a handler to be notified when an information base is added.
     *
     * @param handler the handler to register
     * @throws NullPointerException if handler is null
     */
    public void addInfoBaseAddedListener(InfoBaseAddedHandler handler) {
        Objects.requireNonNull(handler, "handler must not be null");
        addedHandlers.add(handler);
    }

    /**
     * Registers a handler to be notified when an information base is deleted.
     *
     * @param handler the handler to register
     * @throws NullPointerException if handler is null
     */
    public void addInfoBaseDeletedListener(InfoBaseDeletedHandler handler) {
        Objects.requireNonNull(handler, "handler must not be null");
        deletedHandlers.add(handler);
    }

    private Map<String, InfoBase> readInfoBases() throws IOException {
        Map<String, InfoBase> items = new HashMap<>();
        String fileData = clusterFileReader.read(clusterFilePath);

        BracketsNode parsedData;
        try {
            parsedData = BracketsParser.parseBlock(fileData);
        } catch (Exception e) {
            throw new LogParseException("Failed to parse cluster file: " + clusterFilePath, e);
        }

        BracketsNode infoBasesNode;
        int count;
        try {
            infoBasesNode = parsedData.get(INFO_BASES_NODE_INDEX);
            count = infoBasesNode.get(INFO_BASE_COUNT_INDEX).asInt().orElse(0);
        } catch (IndexOutOfBoundsException e) {
            throw new LogParseException(
                    "Invalid cluster file structure: missing info bases node at index " + INFO_BASES_NODE_INDEX
                    + " or its count in " + clusterFilePath, e);
        }

        for (int i = 1; i <= count; i++) {
            try {
                BracketsNode infoBaseNode = infoBasesNode.get(i);
                // У узла-блока вместо строки asString() — null: resolve и matcher упали бы на нём NPE.
                String relativePath = infoBaseNode.get(INFO_BASE_PATH_INDEX).asString();
                String name = infoBaseNode.get(INFO_BASE_NAME_INDEX).asString();
                if (relativePath == null || name == null) {
                    log.warn("Skipping malformed info base entry at index {} in {}: its path or name is not a string",
                            i, clusterFilePath);
                    continue;
                }
                String elPath = clusterFolder.resolve(relativePath).toString();

                for (int j = 0; j < templates.size(); j++) {
                    if (compiledPatterns.get(j).matcher(name).matches()) {
                        String dataBaseName = templates.get(j).getTemplate().replace("[IBNAME]", name);
                        items.put(elPath, new InfoBase(name, dataBaseName));
                        break;
                    }
                }
            } catch (IndexOutOfBoundsException | InvalidPathException e) {
                log.warn("Skipping malformed info base entry at index {} in {}", i, clusterFilePath, e);
            }
        }

        return items;
    }

    private void readInfoBasesAndRaiseEvents() {
        try {
            Map<String, InfoBase> newInfoBases = readInfoBases();

            // Пустой результат поверх непустого почти всегда означает, что файл прочитан в момент
            // атомарной замены (write-temp + rename) и разобран частично, а не что все
            // информационные базы удалили. Применить его сразу — значит разослать «удалены все ИБ»,
            // остановить каждый экспортёр и через долю секунды поднять их заново.
            // Отсутствие файла таким путём не проходит: readInfoBases бросает IOException и
            // снапшот не трогается вовсе; опасен именно УСПЕШНЫЙ разбор пустого содержимого.
            //
            // Но «почти всегда» — не всегда: последнюю ИБ из кластера могли удалить по-настоящему.
            // Поэтому пустое чтение не отбрасывается, а перепроверяется.
            if (newInfoBases.isEmpty() && !infoBases.get().isEmpty() && !isEmptyReadConfirmed()) {
                log.warn("Cluster file {} parsed as empty while {} info base(s) are known, and "
                                + "re-reads disagreed — treating as a partial read and keeping "
                                + "the previous snapshot", clusterFilePath, infoBases.get().size());
                return;
            }

            Map<String, InfoBase> oldInfoBases = infoBases.getAndSet(newInfoBases);
            lastReadFailed.set(false);

            notifyAddedInfoBases(newInfoBases, oldInfoBases);
            notifyDeletedInfoBases(newInfoBases, oldInfoBases);
        } catch (IOException | RuntimeException | Error e) { // NOSONAR java:S1181 - ADR-0018: a failed change does not end the watch
            // Не только сбой чтения и разбора: непойманное здесь убило бы поток наблюдения, и состав
            // кластера перестал бы подхватываться до рестарта. Следующее изменение файла пробует снова.
            lastReadFailed.set(true);
            log.error("Failed to read info bases from {}; watching goes on, the next change of the file is read again",
                    clusterFilePath, e);
        }
    }

    /**
     * Подтверждает, что файл действительно пуст, а не прочитан в момент замены.
     *
     * <p>Ждать следующего события watcher'а для перепроверки нельзя: если последнюю информационную
     * базу удалили и больше файл никто не трогает, события не будет никогда — пустой снапшот не
     * применился бы, экспортёр жил бы до перезапуска менеджера, а в лог бесконечно капало бы одно
     * и то же предупреждение. Поэтому перечитывание делается здесь же, в пределах обработки
     * текущего события, и вопрос закрывается за
     * {@value #EMPTY_READ_CONFIRMATIONS}&times;{@code 200} мс.
     *
     * <p>Окно частичного чтения — это время между созданием временного файла и rename, то есть
     * миллисекунды: к первому же перечитыванию замена завершается и файл читается целиком.
     * По-настоящему пустой файл остаётся пустым во всех попытках.
     *
     * @return {@code true}, если файл пуст во всех перечитываниях и снапшот следует применить
     */
    private boolean isEmptyReadConfirmed() throws IOException {
        for (int attempt = 1; attempt <= EMPTY_READ_CONFIRMATIONS; attempt++) {
            try {
                Thread.sleep(EMPTY_READ_RECHECK_DELAY.toMillis());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                // Сессия заканчивается — не применять «удалены все ИБ» на выходе.
                return false;
            }
            if (!readInfoBases().isEmpty()) {
                return false;
            }
        }
        log.warn("Cluster file {} is confirmed empty after {} re-reads — applying the empty "
                        + "snapshot: all {} known info base(s) will be reported as deleted",
                clusterFilePath, EMPTY_READ_CONFIRMATIONS, infoBases.get().size());
        return true;
    }

    private void notifyAddedInfoBases(Map<String, InfoBase> newInfoBases, Map<String, InfoBase> oldInfoBases) {
        for (Map.Entry<String, InfoBase> entry : newInfoBases.entrySet()) {
            if (!oldInfoBases.containsKey(entry.getKey())) {
                InfoBase ib = entry.getValue();
                log.info("Info base added: {} ({})", ib.name(), entry.getKey());
                notifyHandlersSafely(addedHandlers, entry.getKey(), ib);
            }
        }
    }

    private void notifyDeletedInfoBases(Map<String, InfoBase> newInfoBases, Map<String, InfoBase> oldInfoBases) {
        for (Map.Entry<String, InfoBase> entry : oldInfoBases.entrySet()) {
            if (!newInfoBases.containsKey(entry.getKey())) {
                InfoBase ib = entry.getValue();
                log.info("Info base deleted: {} ({})", ib.name(), entry.getKey());
                notifyHandlersSafely(deletedHandlers, entry.getKey(), ib);
            }
        }
    }

    /**
     * Рассылает событие каждому обработчику; сбой одного, {@link Error} тоже, не мешает остальным.
     *
     * <p>Снимок к этому моменту уже подменён: оборванная рассылка не повторится на следующем
     * изменении, и информационные базы, до которых она не дошла, не поднялись бы никогда.
     */
    private <T> void notifyHandlersSafely(List<T> handlers, String path, InfoBase ib) {
        for (T handler : handlers) {
            try {
                if (handler instanceof InfoBaseAddedHandler addedHandler) {
                    addedHandler.handle(path, ib.name(), ib.dataBaseName());
                } else if (handler instanceof InfoBaseDeletedHandler deletedHandler) {
                    deletedHandler.handle(path, ib.name(), ib.dataBaseName());
                }
            } catch (Exception | Error e) { // NOSONAR java:S1181 - ADR-0018: one handler must not cut the others off
                log.error("Handler {} threw exception for info base: {}", handler.getClass().getName(), ib.name(), e);
            }
        }
    }

    private Thread createWatcherThread() {
        Thread thread = new Thread(this::runWatchLoop, "ClstWatcher-" + clusterFolder.getFileName());
        thread.setDaemon(true);
        return thread;
    }

    /**
     * Обработчик подписки на каталог кластера. Вызывается общим наблюдением и не блокируется: подаёт сигнал
     * потоку наблюдения и пишет строку лога, а debounce и чтение файла — на том потоке. Гибель общего
     * наблюдения отмечает сразу, чтобы {@link #isWatcherDead()} был верен и без потока.
     */
    private final class ClusterFolderListener implements FolderWatchHub.Listener {

        private final long generation;

        ClusterFolderListener(long generation) {
            this.generation = generation;
        }

        @Override
        public void onWatching() {
            signals.add(new Watching(generation));
        }

        @Override
        public void onEvents(List<WatchEvent<?>> events) {
            boolean clusterFileChanged = false;
            for (WatchEvent<?> event : events) {
                if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                    // Очередь событий переполнилась — изменения могли потеряться. Полное перечитывание.
                    log.warn("WatchService OVERFLOW for {} — forcing full rescan", clusterFolder);
                    clusterFileChanged = true;
                } else if (event.context() instanceof Path changed && changed.endsWith(CLUSTER_FILE_NAME)) {
                    clusterFileChanged = true;
                }
            }
            if (clusterFileChanged) {
                signals.add(CHANGED);
            }
        }

        @Override
        public void onLost(String reason) {
            signals.add(new Lost(generation, reason));
        }

        @Override
        public void onBroken(Throwable cause) {
            if (!closing && watcherDead.compareAndSet(false, true)) {
                // Причину уже записало общее наблюдение, неожиданную — со стектрейсом, один раз на все папки.
                log.error("Watching {} stopped unexpectedly: {}. Changes to {} will no longer be picked up "
                                + "until the manager is restarted.",
                        clusterFolder, cause.toString(), CLUSTER_FILE_NAME);
            }
            signals.add(new Broken(cause));
        }
    }

    /**
     * Пытается восстановить наблюдение, потерянное подпиской: ключ каталога стал невалидным, регистрация не
     * удалась или не ответила вовремя.
     *
     * <p>Ключ инвалидируется не только при окончательном исчезновении каталога — пересоздание каталога или
     * моргнувшая сетевая шара дают тот же признак и восстановимы. Каждая попытка — новая подписка; её исход
     * общее наблюдение сообщает не позже чем через 5 с: {@code onWatching} — каталог снова наблюдается, и файл
     * перечитывается, {@code onLost} — попытка не удалась.
     *
     * <p>Попытки ограничены числом и растущей паузой: без потолка на удалённом навсегда каталоге
     * получился бы бесконечный цикл. Исчерпав их, метод поднимает {@link #watcherDead} — отказ
     * становится видимым через {@link #isWatcherDead()} — и возвращает {@code false}. Строку о
     * гибели он пишет сам, поэтому {@link #runWatchLoop} второй не добавляет.
     *
     * @return {@code true}, если наблюдение восстановлено и цикл можно продолжать
     */
    private boolean tryResubscribe(String reason) throws InterruptedException {
        log.error("Lost the watch on {}: {} — attempting to re-register", clusterFolder, reason);

        Duration backoff = REREGISTER_INITIAL_BACKOFF;
        for (int attempt = 1; attempt <= MAX_REREGISTER_ATTEMPTS; attempt++) {
            closeSubscription();
            Thread.sleep(backoff.toMillis());
            long generation = ++subscriptionGeneration;
            subscription = folderWatch.subscribe(clusterFolder, WATCHED_KINDS, new ClusterFolderListener(generation));
            switch (awaitVerdict(generation)) {
                case Broken _ -> {
                    return false;
                }
                case Watching _ -> {
                    log.info("Re-registered watch for {} on attempt {}", clusterFolder, attempt);
                    // Каталог мог смениться целиком, пока наблюдения не было: перечитываем состояние,
                    // иначе разошедшийся снапшот останется незамеченным до следующей записи в файл.
                    readInfoBasesAndRaiseEvents();
                    return true;
                }
                case Lost lost -> log.warn("Re-registration attempt {}/{} for {} failed: {}",
                        attempt, MAX_REREGISTER_ATTEMPTS, clusterFolder, lost.reason());
            }
            backoff = min(backoff.multipliedBy(2), REREGISTER_MAX_BACKOFF);
        }

        watcherDead.set(true);
        log.error("Giving up watching {} after {} failed re-registration attempts. "
                        + "Changes to {} will no longer be picked up until the manager is restarted.",
                clusterFolder, MAX_REREGISTER_ATTEMPTS, CLUSTER_FILE_NAME);
        return false;
    }

    /**
     * Ждёт исхода новой подписки. Сигналы прежних подписок, оставшиеся в очереди, пропускаются: при успехе
     * файл всё равно перечитывается, а запоздалый исход старой подписки не должен подменять вердикт новой.
     */
    private Verdict awaitVerdict(long expectedGeneration) throws InterruptedException {
        while (true) {
            Signal signal = signals.take();
            if (signal instanceof Broken broken) {
                return broken;
            }
            if (signal instanceof Watching watching && watching.generation() == expectedGeneration) {
                return watching;
            }
            if (signal instanceof Lost lost && lost.generation() == expectedGeneration) {
                return lost;
            }
        }
    }

    private void closeSubscription() {
        FolderWatchHub.Subscription current = subscription;
        if (current != null) {
            current.close();
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /**
     * Потеряно ли наблюдение за каталогом окончательно: перерегистрация исчерпана, поток
     * наблюдения вышел не по {@link #close()} или общее наблюдение мертво — погибло или не создалось
     * (ADR-0019). Сбой обработки отдельного изменения сюда не относится — наблюдение после него
     * продолжается (ADR-0018).
     *
     * <p>Предназначено для диагностики (health-детали): экспортёры продолжают работать, но
     * добавление и удаление информационных баз перестаёт подхватываться.
     */
    public boolean isWatcherDead() {
        return watcherDead.get();
    }

    /**
     * Завершилось ли сбоем последнее чтение или разбор {@code 1CV8Clst.lst} (#162).
     *
     * <p>Снимается первым же успешным чтением и применением снимка. Отдельно от {@link #isWatcherDead()}:
     * наблюдатель продолжает следить за файлом, но состав кластера не обновляется, пока файл не
     * починят.
     */
    public boolean isLastReadFailed() {
        return lastReadFailed.get();
    }

    /** True once {@link #close()} has been called and the watcher thread has exited (package-private for tests). */
    boolean isClosed() {
        return closing && !watcherThread.isAlive();
    }

    /**
     * Цикл наблюдения: ждёт сигналов подписки, на изменение файла — debounce и перечитывание. Любой выход не
     * по {@link #close()} — гибель: {@code Error} на этом потоке, прерывание чужим кодом, гибель общего
     * наблюдения. Она поднимает {@link #watcherDead} и пишет ERROR с причиной (ADR-0018); о гибели общего
     * наблюдения — его обработчик, одной строкой. {@code Error} посреди закрытия гибелью не считается —
     * наблюдение и так кончается, — но тоже пишется ERROR, а не пропадает молча.
     *
     * <p>На любом выходе поток снимает свою подписку сам: подписка, поставленная повторной подпиской одновременно с
     * {@link #close()}, на общем наблюдении не остаётся, а погибший наблюдатель не копит сигналы до закрытия.
     */
    private void runWatchLoop() {
        log.debug("Watcher thread started for {}", clusterFolder);
        Throwable failure = null;
        try {
            boolean watching = true;
            while (watching) {
                watching = handle(signals.take());
            }
        } catch (InterruptedException e) {
            // close() прерывает поток сам; чужое прерывание — гибель, и причина идёт в её строку.
            Thread.currentThread().interrupt();
            failure = e;
        } catch (RuntimeException | Error e) { // NOSONAR java:S1181 - ADR-0018: reported below
            failure = e;
        } finally {
            if (!closing) {
                if (watcherDead.compareAndSet(false, true)) {
                    log.error("Watching {} stopped unexpectedly: {}. Changes to {} will no longer be picked up "
                                    + "until the manager is restarted or the folder is registered again.",
                            clusterFolder, String.valueOf(failure), CLUSTER_FILE_NAME, failure);
                }
            } else if (failure instanceof Error) {
                log.error("Watching {} broke while closing", clusterFolder, failure);
            }
            closeSubscription();
        }
        log.debug("Watcher thread stopped for {}", clusterFolder);
    }

    /**
     * Обрабатывает сигнал подписки на потоке наблюдения.
     *
     * @return {@code false} — наблюдение потеряно окончательно, цикл кончается
     */
    private boolean handle(Signal signal) throws InterruptedException {
        return switch (signal) {
            case Broken _ -> false; // the listener has already marked the death
            case Lost lost -> lost.generation() != subscriptionGeneration || tryResubscribe(lost.reason());
            case Changed _ -> {
                // Debounce: wait a bit for file writes to complete, then drop the changes that arrived meanwhile
                Thread.sleep(DEBOUNCE_DELAY.toMillis());
                signals.removeIf(Changed.class::isInstance);
                readInfoBasesAndRaiseEvents();
                yield true;
            }
            case Watching watching -> {
                if (watching.generation() == subscriptionGeneration) {
                    // The folder is registered, and what changed since the constructor read the file gave no event.
                    readInfoBasesAndRaiseEvents();
                }
                yield true;
            }
        };
    }

    @Override
    public void close() throws IOException {
        log.info("Closing ClstWatcher for {}", clusterFolder);

        closing = true;
        closeSubscription();
        watcherThread.interrupt();

        try {
            watcherThread.join(SHUTDOWN_TIMEOUT.toMillis());
            if (watcherThread.isAlive()) {
                log.warn("Watcher thread did not terminate within {} seconds", SHUTDOWN_TIMEOUT.toSeconds());
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for watcher thread to terminate");
        }

        if (ownsFolderWatch) {
            folderWatch.close();
        }
    }

    /**
     * Represents an information base with its name and target database name.
     *
     * @param name         the information base name in 1C
     * @param dataBaseName the target database name for export
     */
    public record InfoBase(String name, String dataBaseName) {
    }
}
