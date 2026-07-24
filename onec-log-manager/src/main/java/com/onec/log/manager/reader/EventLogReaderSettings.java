package com.onec.log.manager.reader;

import com.onec.log.core.PoisonPositions;
import lombok.Data;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicLong;

@Data
public class EventLogReaderSettings {
    private String logFolder = "";
    private boolean liveMode = true;
    private String lgpFileName = "";
    private long lgpStartPosition = 0;
    private long lgfStartPosition = 0;
    private final AtomicLong itemId = new AtomicLong(0);
    // Reading timeout in milliseconds. -1 means infinite (no timeout).
    private int readingTimeout = -1;
    private ZoneId timeZone = ZoneId.systemDefault();
    // C# DateTime defaults to 0001-01-01
    private LocalDateTime skipEventsBeforeDate = LocalDateTime.of(1, 1, 1, 0, 0);
    private long referenceResolutionTimeoutSec = 5;
    private PoisonPositions poisonPositions = PoisonPositions.NONE;
}
