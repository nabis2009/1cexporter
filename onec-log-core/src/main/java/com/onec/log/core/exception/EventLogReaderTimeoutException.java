package com.onec.log.core.exception;

/**
 * Thrown when an event log read operation times out waiting for new events.
 *
 * <p>This exception is thrown in live mode when no new events arrive within the
 * configured timeout period. It signals that the reader should pause or retry.
 *
 * <p>This is an unchecked exception to simplify async API usage.
 *
 * @see com.onec.log.core.EventLogReader#readNextEventLogItem(com.onec.log.core.CancellationToken)
 * @see com.onec.log.core.EventLogExporterSettings#getReadingTimeout()
 */
public class EventLogReaderTimeoutException extends OnecLogException {

    /**
     * Constructs a new timeout exception with the specified message.
     *
     * @param message the detail message describing the timeout condition
     */
    public EventLogReaderTimeoutException(String message) {
        super(message);
    }

    /**
     * Constructs a new timeout exception with the specified message and cause.
     *
     * @param message the detail message describing the timeout condition
     * @param cause the underlying cause of the timeout
     */
    public EventLogReaderTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
