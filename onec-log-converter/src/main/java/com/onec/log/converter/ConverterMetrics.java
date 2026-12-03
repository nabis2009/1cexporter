package com.onec.log.converter;

/**
 * SPI interface for converter-level metrics collection.
 *
 * <p>Implementations bind to a specific metrics framework (e.g., Micrometer)
 * without introducing framework dependencies into the converter module.
 *
 * <p>All methods are safe to call concurrently from multiple threads.
 *
 * @see BracketsNodeToEventLogItemConverter
 */
public interface ConverterMetrics {

    /**
     * Records the duration of a conversion attempt, regardless of outcome.
     *
     * <p>Not called for a node too short to be an event: it is rejected before conversion starts,
     * and only {@link #recordConversionFailure} sees it.
     *
     * @param fileName   the name of the LGP file being converted
     * @param durationMs time spent converting this event in milliseconds
     */
    void recordConversionDuration(String fileName, long durationMs);

    /**
     * Records a reference resolution timeout during conversion.
     *
     * @param fileName the name of the LGP file being converted
     */
    void recordReferenceTimeout(String fileName);

    /**
     * Records a failed conversion: an event the converter could not turn into an item and skipped,
     * so the cursor moves past it and the event is lost. That is a node too short to be an event, a
     * missing or malformed event date, a field parse error, or an unexpected exception.
     *
     * <p>Not called for a reference resolution timeout ({@link #recordReferenceTimeout}: the event is
     * re-read), an interrupt or a cancellation (nothing about the event failed), a failure of the reference
     * resolution or an {@link Error} (the session fails and the next one re-reads the event, ADR-0016,
     * ADR-0017), or a poison skip ({@link #recordPoisonSkipped}).
     *
     * @param fileName the name of the LGP file being converted
     */
    void recordConversionFailure(String fileName);

    /**
     * Records a poison event skipped after its reference resolution repeatedly timed out.
     *
     * <p>Default is a no-op so existing SPI implementations remain source-compatible.
     *
     * @param fileName the name of the LGP file being converted
     */
    default void recordPoisonSkipped(String fileName) {
        // no-op by default
    }

    /**
     * No-op implementation that discards all metrics.
     */
    ConverterMetrics NOOP = new ConverterMetrics() {
        @Override
        public void recordConversionDuration(String fileName, long durationMs) {
            // no-op
        }

        @Override
        public void recordReferenceTimeout(String fileName) {
            // no-op
        }

        @Override
        public void recordConversionFailure(String fileName) {
            // no-op
        }
    };
}
