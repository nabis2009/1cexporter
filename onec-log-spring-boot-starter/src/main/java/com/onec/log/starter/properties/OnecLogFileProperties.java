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

    private String cursorFilePath;
}
