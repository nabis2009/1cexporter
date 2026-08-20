package com.onec.log.starter.properties;

import com.onec.log.starter.validation.SafePath;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

/**
 * Local file storage configuration (JSON/CSV/LOG format).
 */
@Getter
@Setter
@ToString
public class OnecLogFileProperties {

    private boolean enabled;

    @SafePath
    private String outputDirectory;

    @Pattern(regexp = "^(json|csv|log)$", message = "format must be one of: json, csv, log")
    private String format = "json";

    @Min(value = 1, message = "maxFileSizeMb must be at least 1")
    private long maxFileSizeMb = 100;

    private boolean rotationEnabled = true;

    /**
     * Forces each batch to the device before the write completes ({@code FileChannel.force}).
     *
     * <p>On by default: the cursor is written synchronously regardless, and File storage gets no
     * spill buffer (it would share the same disk), so without this a power loss can leave events in
     * the page cache while the cursor already points past them.
     *
     * <p>Global, not per-storage: it applies to storages defined in {@code storages.json} as well.
     */
    private boolean fsync = true;

    private String cursorFilePath;
}
