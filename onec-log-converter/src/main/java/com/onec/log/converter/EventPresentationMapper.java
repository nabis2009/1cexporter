package com.onec.log.converter;

import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.BracketsNode;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import lombok.extern.slf4j.Slf4j;

import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Objects;

/**
 * Maps 1C event log codes to human-readable Russian presentations.
 *
 * <p>Event and application presentations are loaded from JSON resources,
 * enabling easy extension without code changes.
 */
@Slf4j
public class EventPresentationMapper {

    private static final int MAX_RECURSION_DEPTH = 10;

    private static final Map<String, TransactionStatus> TRANSACTION_STATUS_MAP = Map.of(
            "U", TransactionStatus.COMMITTED,
            "C", TransactionStatus.ROLLED_BACK,
            "R", TransactionStatus.IN_PROCESS,
            "N", TransactionStatus.NONE
    );

    private static final Map<String, Severity> SEVERITY_MAP = Map.of(
            "I", Severity.INFORMATION,
            "E", Severity.ERROR,
            "W", Severity.WARNING,
            "N", Severity.NOTE
    );

    private final Map<String, String> eventPresentations;
    private final Map<String, String> applicationPresentations;

    /**
     * Creates a mapper loading event and application presentations from classpath JSON resources.
     *
     * @throws ConfigurationException if any required JSON resource is missing or cannot be parsed
     */
    public EventPresentationMapper() {
        JsonMapper objectMapper = ObjectMapperFactory.createDefault();
        this.eventPresentations = loadJsonMap("event-presentations.json", objectMapper);
        this.applicationPresentations = loadJsonMap("application-presentations.json", objectMapper);
    }

    /**
     * Creates a mapper with explicitly provided presentation maps. Intended for testing.
     *
     * @param eventPresentations map of event codes to Russian presentations
     * @param applicationPresentations map of application codes to Russian presentations
     */
    public EventPresentationMapper(Map<String, String> eventPresentations,
                                   Map<String, String> applicationPresentations) {
        Objects.requireNonNull(eventPresentations, "eventPresentations must not be null");
        Objects.requireNonNull(applicationPresentations, "applicationPresentations must not be null");
        this.eventPresentations = Map.copyOf(eventPresentations);
        this.applicationPresentations = Map.copyOf(applicationPresentations);
    }

    private static Map<String, String> loadJsonMap(String resourceName, JsonMapper objectMapper) {
        try (InputStream is = EventPresentationMapper.class.getClassLoader()
                .getResourceAsStream(resourceName)) {
            if (is == null) {
                throw new ConfigurationException(
                        "Required resource not found on classpath: " + resourceName);
            }
            Map<String, String> loaded = objectMapper.readValue(is, new TypeReference<Map<String, String>>() {});
            return Map.copyOf(loaded);
        } catch (IOException | JacksonException e) {
            throw new ConfigurationException(
                    "Failed to load resource " + resourceName + ": " + e.getMessage(), e);
        }
    }

    public static TransactionStatus getTransactionStatus(String str) {
        if (str == null) {
            return TransactionStatus.NONE;
        }
        return TRANSACTION_STATUS_MAP.getOrDefault(str, TransactionStatus.NONE);
    }

    public static Severity getSeverity(String str) {
        if (str == null) {
            return Severity.NOTE;
        }
        return SEVERITY_MAP.getOrDefault(str, Severity.NOTE);
    }

    public @Nullable String getApplicationPresentation(@Nullable String str) {
        if (str == null) {
            return null;
        }
        return applicationPresentations.getOrDefault(str, str);
    }

    public @Nullable String getEventPresentation(@Nullable String str) {
        if (str == null) {
            return null;
        }
        return eventPresentations.getOrDefault(str, str);
    }

    public static String getData(BracketsNode node) {
        return getData(node, 0);
    }

    private static String getData(BracketsNode node, int depth) {
        if (node == null || node.getCount() == 0) {
            return "";
        }

        if (depth > MAX_RECURSION_DEPTH) {
            log.warn("Maximum recursion depth {} exceeded while parsing data node", MAX_RECURSION_DEPTH);
            return "[max depth exceeded]";
        }

        String dataType = node.get(0).asString();
        if (dataType == null) {
            return "";
        }

        if (node.getCount() < 2) {
            return "";
        }

        return switch (dataType) {
            case "R", "S" -> {
                String val = node.get(1).asString();
                yield val != null ? val : "";
            }
            case "U" -> "";
            case "B" -> "0".equals(node.get(1).asString()) ? "false" : "true";
            case "P" -> parseComplexData(node, depth);
            default -> "";
        };
    }

    private static String parseComplexData(BracketsNode node, int depth) {
        BracketsNode subDataNode = node.get(1);
        int subDataCount = subDataNode.getCount() - 1;

        StringBuilder str = new StringBuilder();
        if (subDataCount > 0) {
            for (int i = 1; i <= subDataCount; i++) {
                String value = getData(subDataNode.get(i), depth + 1);
                if (!value.isEmpty()) {
                    str.append("Item ").append(i).append(": ").append(value).append('\n');
                }
            }
        }
        return str.toString();
    }
}
