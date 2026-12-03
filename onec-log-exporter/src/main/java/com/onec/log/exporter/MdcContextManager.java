package com.onec.log.exporter;

import com.onec.log.core.ExportContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Manages MDC (Mapped Diagnostic Context) propagation through the export pipeline.
 *
 * <p>Provides methods for applying/clearing MDC keys, running tasks with MDC context,
 * and propagating MDC across {@link CompletableFuture} async boundaries (e.g. virtual threads).
 *
 * <h2>MDC Keys</h2>
 * <ul>
 *   <li>{@code exporterId} — unique exporter instance identifier</li>
 *   <li>{@code databaseName} — 1C information base name</li>
 *   <li>{@code lgpFile} — current .lgp file being read</li>
 *   <li>{@code storageType} — target storage backend</li>
 *   <li>{@code phase} — current processing phase (e.g. "spill", "replay")</li>
 * </ul>
 */
public final class MdcContextManager {

    public static final String KEY_EXPORTER_ID = "exporterId";
    public static final String KEY_DATABASE_NAME = "databaseName";
    public static final String KEY_LGP_FILE = "lgpFile";
    public static final String KEY_STORAGE_TYPE = "storageType";
    public static final String KEY_PHASE = "phase";

    /**
     * Lexically-scoped current export context. Use {@link #currentContext()} to access it.
     *
     * <p>Backed by {@link ScopedValue} — stable in JDK 25 and designed for virtual threads.
     * SLF4J MDC writes remain because logging is still backed by ThreadLocal; the ScopedValue
     * provides a leak-proof handle for non-logging consumers.
     */
    private static final ScopedValue<ExportContext> CURRENT_CONTEXT = ScopedValue.newInstance();

    private MdcContextManager() {
    }

    /**
     * Returns the export context bound to the current scope, if any.
     *
     * <p>Public API for downstream consumers to access the current export context
     * without depending on MDC internals. Returns {@code null} when called outside
     * of a {@link #runWithContext} scope.
     *
     * @return the active context, or {@code null} when not running inside {@link #runWithContext}
     */
    public static @Nullable ExportContext currentContext() {
        return CURRENT_CONTEXT.isBound() ? CURRENT_CONTEXT.get() : null;
    }

    /**
     * Applies the given export context to the current thread's MDC.
     *
     * @param context the export context to apply
     */
    public static void applyToMdc(@NotNull ExportContext context) {
        Objects.requireNonNull(context, "context must not be null");
        MDC.put(KEY_EXPORTER_ID, context.exporterId());
        MDC.put(KEY_DATABASE_NAME, context.databaseName());
        if (context.lgpFile() != null) {
            MDC.put(KEY_LGP_FILE, context.lgpFile());
        } else {
            MDC.remove(KEY_LGP_FILE);
        }
        MDC.put(KEY_STORAGE_TYPE, context.storageType().name().toLowerCase(Locale.ROOT));
    }

    /**
     * Clears all export-related MDC keys from the current thread.
     */
    public static void clearMdc() {
        MDC.remove(KEY_EXPORTER_ID);
        MDC.remove(KEY_DATABASE_NAME);
        MDC.remove(KEY_LGP_FILE);
        MDC.remove(KEY_STORAGE_TYPE);
        MDC.remove(KEY_PHASE);
    }

    /**
     * Updates the lgpFile MDC key in the current thread.
     *
     * @param lgpFile the new .lgp file name; if null, the key is removed
     */
    public static void updateLgpFile(String lgpFile) {
        if (lgpFile != null) {
            MDC.put(KEY_LGP_FILE, lgpFile);
        } else {
            MDC.remove(KEY_LGP_FILE);
        }
    }

    /**
     * Sets the storageType MDC key in the current thread.
     *
     * @param storageType the storage type name
     */
    public static void setStorageType(@NotNull String storageType) {
        Objects.requireNonNull(storageType, "storageType must not be null");
        MDC.put(KEY_STORAGE_TYPE, storageType);
    }

    /**
     * Removes the storageType MDC key from the current thread.
     */
    public static void clearStorageType() {
        MDC.remove(KEY_STORAGE_TYPE);
    }

    /**
     * Sets the phase MDC key in the current thread.
     *
     * @param phase the phase name (e.g. "spill", "replay")
     */
    public static void setPhase(@NotNull String phase) {
        Objects.requireNonNull(phase, "phase must not be null");
        MDC.put(KEY_PHASE, phase);
    }

    /**
     * Removes the phase MDC key from the current thread.
     */
    public static void clearPhase() {
        MDC.remove(KEY_PHASE);
    }

    /**
     * Runs a task within the given export context, setting MDC keys for
     * the duration of the task and clearing them afterwards.
     *
     * @param context the export context
     * @param task    the task to run
     */
    public static void runWithContext(@NotNull ExportContext context, @NotNull Runnable task) {
        Objects.requireNonNull(context, "context must not be null");
        Objects.requireNonNull(task, "task must not be null");
        ScopedValue.where(CURRENT_CONTEXT, context).run(() -> {
            applyToMdc(context);
            try {
                task.run();
            } finally {
                clearMdc();
            }
        });
    }

    /**
     * Runs a {@link Runnable} asynchronously on the given executor, propagating the
     * caller's MDC context to the async thread.
     *
     * @param task     the task to run
     * @param executor the executor to run the task on
     * @return a CompletableFuture that completes when the task finishes
     */
    public static CompletableFuture<Void> runWithMdc(@NotNull Runnable task,
                                                     @NotNull Executor executor) {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        return CompletableFuture.runAsync(() -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            setMdc(callerMdc);
            try {
                task.run();
            } finally {
                restoreOrClearMdc(previousMdc);
            }
        }, executor);
    }

    /**
     * Runs a {@link Supplier} asynchronously on the given executor, propagating the
     * caller's MDC context to the async thread.
     *
     * @param supplier the supplier to execute
     * @param executor the executor to run the supplier on
     * @param <T>      the return type
     * @return a CompletableFuture that completes with the supplier's result
     */
    public static <T> CompletableFuture<T> supplyWithMdc(@NotNull Supplier<T> supplier,
                                                          @NotNull Executor executor) {
        Map<String, String> callerMdc = MDC.getCopyOfContextMap();
        return CompletableFuture.supplyAsync(() -> {
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            setMdc(callerMdc);
            try {
                return supplier.get();
            } finally {
                restoreOrClearMdc(previousMdc);
            }
        }, executor);
    }

    /**
     * Executes {@code supplier} synchronously on the current thread under the given MDC snapshot,
     * restoring the thread's previous MDC afterwards.
     *
     * <p>Intended for {@link CompletableFuture} continuations (such as {@code .handle} or
     * {@code .thenCompose}) that run on foreign threads after asynchronous I/O (#135). When
     * {@code callerMdc} is {@code null}, any unrelated MDC already on the current thread is cleared
     * for the duration of the call and restored in {@code finally}.
     *
     * @param callerMdc snapshot taken on the originating thread via {@link MDC#getCopyOfContextMap()};
     *                  may be null
     * @param supplier  the work to execute
     * @param <T>       return type
     * @return the supplier's result
     */
    public static <T> T callWithMdc(@Nullable Map<String, String> callerMdc, @NotNull Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier must not be null");
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        restoreOrClearMdc(callerMdc);
        try {
            return supplier.get();
        } finally {
            restoreOrClearMdc(previousMdc);
        }
    }

    private static void setMdc(Map<String, String> mdcMap) {
        if (mdcMap != null) {
            MDC.setContextMap(mdcMap);
        }
    }

    private static void restoreOrClearMdc(Map<String, String> mdcMap) {
        if (mdcMap != null) {
            MDC.setContextMap(mdcMap);
        } else {
            MDC.clear();
        }
    }
}
