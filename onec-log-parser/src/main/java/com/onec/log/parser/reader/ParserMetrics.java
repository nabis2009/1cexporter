package com.onec.log.parser.reader;

import com.onec.log.model.ObjectType;

/**
 * SPI interface for parser-level metrics collection.
 *
 * <p>Implementations bind to a specific metrics framework (e.g., Micrometer)
 * without introducing framework dependencies into the parser module.
 *
 * <p>All methods are safe to call concurrently from multiple threads.
 *
 * @see LgpReader
 * @see LgfReader
 */
public interface ParserMetrics {

    /**
     * Records a successfully parsed event from an LGP file.
     *
     * @param lgpFileName the name of the LGP file being read
     * @param durationMs  time spent parsing this event in milliseconds
     */
    void recordEventParsed(String lgpFileName, long durationMs);

    /**
     * Records a skipped event (converter returned empty, e.g., filtered by date).
     *
     * @param lgpFileName the name of the LGP file being read
     */
    void recordEventSkipped(String lgpFileName);

    /**
     * Registers gauge suppliers for LGF cache statistics.
     *
     * <p>Called once during LgfReader initialization. Implementations should
     * register gauges that periodically read from the supplied functions.
     *
     * @param lgfPath          the path to the LGF file (used as tag)
     * @param hitRateSupplier  supplier returning cache hit rate (0.0 to 1.0)
     * @param sizeSupplier     supplier returning current cache size
     * @param evictionSupplier supplier returning total eviction count
     */
    void registerCacheGauges(String lgfPath,
                             java.util.function.Supplier<Number> hitRateSupplier,
                             java.util.function.Supplier<Number> sizeSupplier,
                             java.util.function.Supplier<Number> evictionSupplier);

    /**
     * Records time spent waiting for the read lock in LgpReader.
     *
     * <p>Helps identify lock contention when multiple threads access the same LGP file.
     *
     * @param lgpFileName the name of the LGP file
     * @param waitMs      time spent waiting for the lock in milliseconds
     */
    default void recordLockWait(String lgpFileName, long waitMs) {
        // default no-op for backward compatibility
    }

    /**
     * Records a parse error (a {@code LogParseException} raised while reading an LGP/LGF file).
     *
     * <p>Feeds the "parse errors rising" alert (ТЗ 7.3/8.4). Default no-op for backward compatibility.
     *
     * @param fileName the LGP/LGF file being read
     * @param reason   short, low-cardinality reason category (e.g. {@code "read"}, {@code "io"}, {@code "init"})
     */
    default void recordParseError(String fileName, String reason) {
        // default no-op for backward compatibility
    }

    /**
     * Records an {@code .lgp} rotation forced by the drain deadline: the old file was still being
     * written when the timeout expired, so events appended to it afterwards are permanently lost.
     *
     * <p>This is the only rotation outcome with potential data loss, hence its own counter — the
     * accompanying WARN alone would require log scraping to alert on. Default no-op for backward
     * compatibility.
     *
     * @param lgpFileName the old LGP file that was abandoned while still growing
     */
    default void recordRotationForced(String lgpFileName) {
        // default no-op for backward compatibility
    }

    /**
     * Records log data discarded without being parsed, in characters.
     *
     * <p>Distinct from {@link #recordEventSkipped}: a skipped event was read and rejected, this is
     * data that never became an event or a reference at all. Today the only source is a node outgrowing
     * the pending-data limit, where the alternative to discarding is an OOM — in an {@code .lgp} or in the
     * {@code .lgf}. A WARN alone is not enough — it requires log scraping to notice, and the amount
     * matters for judging the damage.
     *
     * <p>Default no-op so SPI implementations outside this module keep compiling.
     *
     * @param fileName     the {@code .lgp} file name, or the full path of the {@code .lgf}, as in the
     *                     other {@code .lgf} series
     * @param droppedChars number of characters discarded
     */
    default void recordDataDropped(String fileName, long droppedChars) {
        // no-op
    }

    /**
     * Records a reference the {@code .lgf} does not have: a lookup that found nothing even after reading
     * the whole file, so the event that carries the reference is written with an empty value. Counted per
     * lookup — per affected event — not per distinct reference. A lookup cut short by a cancellation is not
     * counted: its answer is not used.
     *
     * <p>Without it the miss left only a DEBUG line, and a broken {@code .lgf} whose tail stays under the
     * pending-data limit looked the same as a healthy one. Default no-op so SPI implementations outside
     * this module keep compiling.
     *
     * @param lgfPath the full path of the {@code .lgf}, as in the other {@code .lgf} series
     * @param type    the type of the missing reference
     */
    default void recordReferenceMissing(String lgfPath, ObjectType type) {
        // no-op
    }

    /**
     * No-op implementation that discards all metrics.
     */
    ParserMetrics NOOP = new ParserMetrics() {
        @Override
        public void recordEventParsed(String lgpFileName, long durationMs) {
            // no-op
        }

        @Override
        public void recordEventSkipped(String lgpFileName) {
            // no-op
        }

        @Override
        public void registerCacheGauges(String lgfPath,
                                        java.util.function.Supplier<Number> hitRateSupplier,
                                        java.util.function.Supplier<Number> sizeSupplier,
                                        java.util.function.Supplier<Number> evictionSupplier) {
            // no-op
        }
    };
}
