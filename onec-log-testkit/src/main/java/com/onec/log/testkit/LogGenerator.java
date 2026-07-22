package com.onec.log.testkit;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Objects;

public class LogGenerator {

    private static final String PATH_NOT_NULL_MESSAGE = "path must not be null";

    private LogGenerator() {
        throw new UnsupportedOperationException("Utility class");
    }

    public static void createValidLog(Path path, int eventCount) throws IOException {
        createValidLog(path, eventCount, TestDataGenerator.DEFAULT_DATE_TIME);
    }

    public static void createValidLog(Path path, int eventCount, LocalDateTime baseDateTime) throws IOException {
        Objects.requireNonNull(path, PATH_NOT_NULL_MESSAGE);
        Objects.requireNonNull(baseDateTime, "baseDateTime must not be null");
        if (eventCount < 0) {
            throw new IllegalArgumentException("eventCount must not be negative: " + eventCount);
        }
        MockLogFileGenerator generator = MockLogFileGenerator.create().withHeader(true);
        for (int i = 0; i < eventCount; i++) {
            generator.addStandardEvent(new MockLogFileGenerator.StandardEvent(
                baseDateTime.plusSeconds(i), "R", 1, 1, 1, 1, "I", "Event " + i
            ));
        }
        generator.generate(path);
    }

    public static void createComplexLog(Path path) throws IOException {
        createComplexLog(path, TestDataGenerator.DEFAULT_DATE_TIME);
    }

    public static void createComplexLog(Path path, LocalDateTime dateTime) throws IOException {
        Objects.requireNonNull(path, PATH_NOT_NULL_MESSAGE);
        Objects.requireNonNull(dateTime, "dateTime must not be null");
        MockLogFileGenerator.create()
            .withHeader(true)
            .addStandardEvent(new MockLogFileGenerator.StandardEvent(
                dateTime, "R", 1, 1, 1, 1, "I",
                "Multi\nLine\nEvent with \"quotes\""))
            .generate(path);
    }

    public static void createCorruptedLog(Path path) throws IOException {
        Objects.requireNonNull(path, PATH_NOT_NULL_MESSAGE);
        MockLogFileGenerator.create()
            .withHeader(true)
            .addRawEvent("{Unfinished Event")
            .generate(path);
    }
}
