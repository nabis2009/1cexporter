package com.onec.log.starter.properties;

import com.onec.log.core.EventLogExporterSettings;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Event-log parser configuration ({@code 1Cv8.lgf} reference cache limits).
 */
@Getter
@Setter
@ToString
public class OnecLogParserProperties {

    /**
     * Maximum number of entries in each {@code .lgf} reference cache ({@code objects} and
     * {@code referencedObjects}). Default: 10,000.
     */
    @Min(value = 1, message = "lgfCacheMaxSize must be at least 1")
    private int lgfCacheMaxSize = EventLogExporterSettings.DEFAULT_LGF_CACHE_MAX_SIZE;

    /**
     * Expire-after-write TTL in seconds for cached {@code .lgf} references.
     *
     * <p>Expire-after-write (not expire-after-access) is kept intentionally so that if 1C replaces
     * {@code 1Cv8.lgf}, hot references still refresh within this window instead of staying stale
     * until restart. Raise on large stable bases to reduce periodic full rescans. Default: 3,600.
     */
    @Min(value = 1, message = "lgfCacheTtlSec must be at least 1")
    private long lgfCacheTtlSec = EventLogExporterSettings.DEFAULT_LGF_CACHE_TTL_SEC;
}
