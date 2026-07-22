package com.onec.log.manager;

import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.BracketsNode;
import com.onec.log.parser.BracketsParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Monitors a 1C cluster folder for changes to the cluster configuration file (1CV8Clst.lst).
 * Notifies registered handlers when information bases are added or removed.
 *
 * <p>This class is thread-safe. Handlers can be added from any thread, and events
 * are delivered from the internal watcher thread.
 */
public class ClstWatcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClstWatcher.class);

    private static final String CLUSTER_FILE_NAME = "1CV8Clst.lst";
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEBOUNCE_DELAY = Duration.ofMillis(100);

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

    private final Path clusterFolder;
    private final Path clusterFilePath;
    private final List<TemplateItem> templates;
    private final List<Pattern> compiledPatterns;
    private final WatchService watchService;
    private final AtomicReference<Map<String, InfoBase>> infoBases = new AtomicReference<>(Map.of());

    private final List<InfoBaseAddedHandler> addedHandlers = new CopyOnWriteArrayList<>();
    private final List<InfoBaseDeletedHandler> deletedHandlers = new CopyOnWriteArrayList<>();
    private final Thread watcherThread;

    /**
     * Creates a new ClstWatcher for the specified cluster folder.
     *
     * @param folder    the path to the 1C cluster folder containing 1CV8Clst.lst
     * @param templates the list of template items for matching information base names
     * @throws IOException               if the cluster file cannot be read or watcher cannot be initialized
     * @throws LogFileNotFoundException  if the 1CV8Clst.lst file does not exist
     * @throws NullPointerException      if folder or templates is null
     */
    public ClstWatcher(String folder, List<TemplateItem> templates) throws IOException {
        Objects.requireNonNull(folder, "folder must not be null");
        Objects.requireNonNull(templates, "templates must not be null");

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

        WatchService ws = null;
        Thread wt = null;
        try {
            ws = FileSystems.getDefault().newWatchService();
            clusterFolder.register(ws, StandardWatchEventKinds.ENTRY_MODIFY);
            wt = createWatcherThread(ws);
            wt.start();
            log.info("Started watching cluster folder: {}", clusterFolder);
        } catch (IOException e) {
            if (ws != null) {
                try {
                    ws.close();
                } catch (IOException closeEx) {
                    e.addSuppressed(closeEx);
                }
            }
            throw e;
        }

        this.watchService = ws;
        this.watcherThread = wt;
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
        String fileData = Files.readString(clusterFilePath);

        BracketsNode parsedData;
        try {
            parsedData = BracketsParser.parseBlock(fileData);
        } catch (Exception e) {
            throw new LogParseException("Failed to parse cluster file: " + clusterFilePath, e);
        }

        BracketsNode infoBasesNode;
        try {
            infoBasesNode = parsedData.get(INFO_BASES_NODE_INDEX);
        } catch (IndexOutOfBoundsException e) {
            throw new LogParseException(
                    "Invalid cluster file structure: missing info bases node at index " + INFO_BASES_NODE_INDEX
                    + " in " + clusterFilePath, e);
        }
        int count = infoBasesNode.get(INFO_BASE_COUNT_INDEX).asInt().orElse(0);

        for (int i = 1; i <= count; i++) {
            try {
                BracketsNode infoBaseNode = infoBasesNode.get(i);
                String elPath = clusterFolder.resolve(infoBaseNode.get(INFO_BASE_PATH_INDEX).asString()).toString();
                String name = infoBaseNode.get(INFO_BASE_NAME_INDEX).asString();

                for (int j = 0; j < templates.size(); j++) {
                    if (compiledPatterns.get(j).matcher(name).matches()) {
                        String dataBaseName = templates.get(j).getTemplate().replace("[IBNAME]", name);
                        items.put(elPath, new InfoBase(name, dataBaseName));
                        break;
                    }
                }
            } catch (IndexOutOfBoundsException e) {
                log.warn("Skipping malformed info base entry at index {} in {}", i, clusterFilePath, e);
            }
        }

        return items;
    }

    private void readInfoBasesAndRaiseEvents() {
        try {
            Map<String, InfoBase> newInfoBases = readInfoBases();
            Map<String, InfoBase> oldInfoBases = infoBases.getAndSet(newInfoBases);

            notifyAddedInfoBases(newInfoBases, oldInfoBases);
            notifyDeletedInfoBases(newInfoBases, oldInfoBases);
        } catch (IOException | LogParseException e) {
            log.error("Failed to read info bases from {}", clusterFilePath, e);
        }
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

    private <T> void notifyHandlersSafely(List<T> handlers, String path, InfoBase ib) {
        for (T handler : handlers) {
            try {
                if (handler instanceof InfoBaseAddedHandler addedHandler) {
                    addedHandler.handle(path, ib.name(), ib.dataBaseName());
                } else if (handler instanceof InfoBaseDeletedHandler deletedHandler) {
                    deletedHandler.handle(path, ib.name(), ib.dataBaseName());
                }
            } catch (Exception e) {
                log.error("Handler {} threw exception for info base: {}", handler.getClass().getName(), ib.name(), e);
            }
        }
    }

    private Thread createWatcherThread(WatchService ws) {
        Thread thread = new Thread(() -> runWatchLoop(ws), "ClstWatcher-" + clusterFolder.getFileName());
        thread.setDaemon(true);
        return thread;
    }

    /** Inspects pending events for this key, returning whether the cluster file changed (or events overflowed). */
    private boolean isClusterFileChanged(WatchKey key) {
        boolean clusterFileChanged = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                // Kernel event buffer overflowed — we may have missed changes.
                // Force a full rescan to recover.
                log.warn("WatchService OVERFLOW for {} — forcing full rescan", clusterFolder);
                clusterFileChanged = true;
                continue;
            }
            Path changed = (Path) event.context();
            if (changed != null && changed.endsWith(CLUSTER_FILE_NAME)) {
                clusterFileChanged = true;
            }
        }
        return clusterFileChanged;
    }

    private void runWatchLoop(WatchService ws) {
        log.debug("Watcher thread started for {}", clusterFolder);
        try {
            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key = ws.take();

                if (isClusterFileChanged(key)) {
                    // Debounce: wait a bit for file writes to complete
                    Thread.sleep(DEBOUNCE_DELAY.toMillis());

                    // Drain any events that arrived during the debounce window
                    key.pollEvents();

                    readInfoBasesAndRaiseEvents();
                }

                if (!key.reset()) {
                    log.warn("Watch key is no longer valid for {}", clusterFolder);
                    break;
                }
            }
        } catch (InterruptedException _) {
            log.debug("Watcher thread interrupted for {}", clusterFolder);
            Thread.currentThread().interrupt();
        } catch (ClosedWatchServiceException _) {
            log.debug("Watch service closed for {}", clusterFolder);
        }
        log.debug("Watcher thread stopped for {}", clusterFolder);
    }

    @Override
    public void close() throws IOException {
        log.info("Closing ClstWatcher for {}", clusterFolder);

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

        watchService.close();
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
