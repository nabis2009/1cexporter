package com.onec.log.parser.reader;

import com.onec.log.converter.ConverterMetrics;
import com.onec.log.converter.EventPresentationMapper;
import org.jetbrains.annotations.Nullable;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Configuration for creating an {@link LgpReader} with an internally-owned converter.
 *
 * <p>Groups all parameters needed for the "owned converter" construction path,
 * replacing the telescoping constructor chain.
 *
 * @param lgpPath path to the .lgp file
 * @param timeZone time zone for event timestamps
 * @param lgfReader reference dictionary reader
 * @param skipEventsBeforeDate skip events earlier than this date, may be null
 * @param referenceResolutionTimeoutSec timeout for resolving references (seconds)
 * @param parserMetrics parser metrics, may be null (defaults to NOOP)
 * @param converterMetrics converter metrics, may be null (defaults to NOOP)
 * @param presentationMapper shared presentation mapper, may be null (creates new instance)
 */
public record LgpReaderConfig(
        String lgpPath,
        ZoneId timeZone,
        LgfReader lgfReader,
        @Nullable LocalDateTime skipEventsBeforeDate,
        long referenceResolutionTimeoutSec,
        @Nullable ParserMetrics parserMetrics,
        @Nullable ConverterMetrics converterMetrics,
        @Nullable EventPresentationMapper presentationMapper) {

    public static final long DEFAULT_REFERENCE_RESOLUTION_TIMEOUT_SEC = 5;

    public LgpReaderConfig {
        Objects.requireNonNull(lgpPath, "lgpPath cannot be null");
        Objects.requireNonNull(timeZone, "timeZone cannot be null");
        Objects.requireNonNull(lgfReader, "lgfReader cannot be null");
        if (referenceResolutionTimeoutSec <= 0) {
            throw new IllegalArgumentException(
                    "referenceResolutionTimeoutSec must be positive, got: " + referenceResolutionTimeoutSec);
        }
    }

    /**
     * Convenience constructor with default timeout and no optional parameters.
     */
    public LgpReaderConfig(String lgpPath, ZoneId timeZone, LgfReader lgfReader,
                           @Nullable LocalDateTime skipEventsBeforeDate) {
        this(lgpPath, timeZone, lgfReader, skipEventsBeforeDate,
                DEFAULT_REFERENCE_RESOLUTION_TIMEOUT_SEC, null, null, null);
    }
}
