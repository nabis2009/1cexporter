package com.onec.log.manager.reader;

import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.core.PoisonPositions;
import lombok.Data;
import org.jetbrains.annotations.ApiStatus;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Настройки {@link EventLogFileReader}. Внутренний класс модуля: заполняется
 * {@link EventLogReaderAdapter} из {@link com.onec.log.core.EventLogExporterSettings} и больше
 * нигде за пределами {@code onec-log-manager} не используется.
 */
@ApiStatus.Internal
@Data
public class EventLogReaderSettings {
    private String logFolder = "";
    private boolean liveMode = true;
    private String lgpFileName = "";
    private long lgpStartPosition = 0;
    private long lgfStartPosition = 0;
    private final AtomicLong itemId = new AtomicLong(0);
    /**
     * Сколько ждать новых событий в live-режиме, в миллисекундах.
     *
     * <p>Единицы вынесены в имя намеренно. Снаружи модуля тот же параметр задаётся в
     * <em>секундах</em> ({@code onec.log.reading-timeout},
     * {@link com.onec.log.core.EventLogExporterSettings#getReadingTimeout()}), и конверсию делает
     * ровно одно место — {@link EventLogReaderAdapter}. Раньше поле называлось
     * {@code readingTimeout} и получало секунды без пересчёта, из-за чего читатель ждал 5 мс
     * вместо 5 с.
     *
     * <p>{@code -1} означает «ждать бесконечно» и достижимо только при прямой сборке настроек:
     * {@code EventLogExporterSettings.setReadingTimeout} запрещает значения {@code <= 0}.
     */
    private long readingTimeoutMs = -1;
    private ZoneId timeZone = ZoneId.systemDefault();
    // C# DateTime defaults to 0001-01-01
    private LocalDateTime skipEventsBeforeDate = LocalDateTime.of(1, 1, 1, 0, 0);
    private long referenceResolutionTimeoutSec = 5;
    private int lgfCacheMaxSize = EventLogExporterSettings.DEFAULT_LGF_CACHE_MAX_SIZE;
    private long lgfCacheTtlSec = EventLogExporterSettings.DEFAULT_LGF_CACHE_TTL_SEC;
    private PoisonPositions poisonPositions = PoisonPositions.NONE;

    /**
     * How long to keep draining the old {@code .lgp} after a newer one appears, in milliseconds.
     *
     * <p>1C keeps appending to a file for a short while after creating its successor, and switching
     * on the first {@code null} loses that tail permanently — the reader never goes back. The drain
     * waits for a clean end of stream instead, bounded by this timeout so a file that keeps growing
     * forever cannot stall the rotation. Expiry is reported as a WARN, never silently.
     */
    private long rotationDrainTimeoutMs = 2000;
}
