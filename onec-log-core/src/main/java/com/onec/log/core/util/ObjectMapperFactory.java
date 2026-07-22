package com.onec.log.core.util;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Factory for creating pre-configured {@link JsonMapper} instances.
 *
 * <p>Ensures consistent Jackson configuration across all modules:
 * <ul>
 *   <li>ISO-8601 date format by default (Jackson 3.x default behavior)</li>
 *   <li>{@link DeserializationFeature#FAIL_ON_UNKNOWN_PROPERTIES} disabled for
 *       forward compatibility with evolving schemas</li>
 * </ul>
 */
public final class ObjectMapperFactory {

    private ObjectMapperFactory() {
    }

    /**
     * Creates a new {@link JsonMapper} with the default project configuration.
     *
     * @return a configured JsonMapper instance
     */
    public static JsonMapper createDefault() {
        return JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }
}
