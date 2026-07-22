package com.onec.log.testkit;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Generates mock 1C log files (.lgp) for testing purposes.
 * Supports generating files with specific event structures, encoding, and size.
 */
public class MockLogFileGenerator {

    private static final String HEADER = "1CV8LOG(ver 2.0)";
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String DEFAULT_GUID = "00000000-0000-0000-0000-000000000001";

    private final List<String> rawEvents = new ArrayList<>();
    private Charset charset = StandardCharsets.UTF_8;
    private boolean includeHeader = true;
    private String guidBlock = "{" + DEFAULT_GUID + "}";

    /**
     * Creates a new generator instance.
     * @return The generator.
     */
    public static MockLogFileGenerator create() {
        return new MockLogFileGenerator();
    }

    /**
     * Sets the charset for the generated file.
     * @param charset The charset (default UTF-8).
     * @return This generator.
     */
    public MockLogFileGenerator withCharset(Charset charset) {
        this.charset = Objects.requireNonNull(charset, "charset must not be null");
        return this;
    }

    /**
     * Controls whether to include the standard 1C log header.
     * @param includeHeader True to include.
     * @return This generator.
     */
    public MockLogFileGenerator withHeader(boolean includeHeader) {
        this.includeHeader = includeHeader;
        return this;
    }

    /**
     * Sets the GUID block string (the first block in the file).
     * @param guidBlock The GUID block string.
     * @return This generator.
     */
    public MockLogFileGenerator withGuidBlock(String guidBlock) {
        this.guidBlock = guidBlock;
        return this;
    }

    /**
     * Adds a raw event string.
     * @param rawEvent The event string (e.g. "{20230101...}").
     * @return This generator.
     */
    public MockLogFileGenerator addRawEvent(String rawEvent) {
        this.rawEvents.add(rawEvent);
        return this;
    }

    /**
     * Adds an event constructed via the builder.
     * @param builder The node builder representing the event.
     * @return This generator.
     */
    public MockLogFileGenerator addEvent(BracketsNodeBuilder builder) {
        return addRawEvent(builder.build());
    }

    /**
     * Represents a standard event parameters.
     */
    public record StandardEvent(
        LocalDateTime date,
        String transactionStatus,
        int userRefId,
        int computerRefId,
        int appRefId,
        int eventRefId,
        String severity,
        String comment
    ) {}

    /**
     * Adds a standard event with customizable fields.
     * @param event The event parameters.
     * @return This generator.
     */
    public MockLogFileGenerator addStandardEvent(StandardEvent event) {
        BracketsNodeBuilder builder = BracketsNodeBuilder.root()
            .add(event.date().format(DATE_FORMATTER)) // 0: Date
            .add(event.transactionStatus()) // 1: Status
            .addNode(b -> b // 2: Transaction Data
                .add(toTransactionDateHex(event.date())) // DateHex
                .add("0") // NumberHex (simplified)
            )
            .add(event.userRefId()) // 3: User
            .add(event.computerRefId()) // 4: Computer
            .add(event.appRefId()) // 5: App
            .add(0) // 6: Connection
            .add(event.eventRefId()) // 7: Event
            .add(event.severity()) // 8: Severity
            .add(event.comment()) // 9: Comment
            .add(0) // 10: Metadata
            .addNode(b -> {}) // 11: Data
            .add("") // 12: Data Presentation
            .add(0) // 13: Server
            .add(0) // 14: Main Port
            .add(0) // 15: Add Port
            .add(0); // 16: Session

        return addEvent(builder);
    }

    /**
     * Generates the file at the specified path.
     * @param path The path to write to.
     * @throws IOException If an I/O error occurs.
     */
    public void generate(Path path) throws IOException {
        // Uses "\n" (LF) explicitly — Java string literal is always 0x0A regardless of platform.
        // Do NOT replace with writer.newLine() which is platform-dependent.
        try (BufferedWriter writer = Files.newBufferedWriter(path, charset)) {
            if (includeHeader) {
                writer.write(HEADER);
                writer.write("\n");
            }

            if (guidBlock != null && !guidBlock.isEmpty()) {
                writer.write(guidBlock);
                writer.write(","); // Standard separator
                writer.write("\n");
            }

            for (int i = 0; i < rawEvents.size(); i++) {
                writer.write(rawEvents.get(i));
                if (i < rawEvents.size() - 1) {
                    writer.write(",");
                }
                writer.write("\n");
            }
        }
    }

    /**
     * Generates a sample .lgf file.
     * @param path The path to write to.
     * @throws IOException If an I/O error occurs.
     */
    public static void generateLgfFile(Path path) throws IOException {
        String content = """
                {1,894957e2-45e3-467a-93f5-0818314125b2,"User 1",1}
                {2,"Computer 1",1}
                {3,"App 1",1}
                {4,"Event 1",1}
                {5,00000000-0000-0000-0000-000000000000,"Metadata 1",1}
                {6,"Server 1",1}
                {7,"MainPort 1",1}
                {8,"AddPort 1",1}
                """;
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    /**
     * Generates a sample .lgp file with specified number of events.
     * @param path The path to write to.
     * @param count The number of events.
     * @throws IOException If an I/O error occurs.
     */
    public static void generateLgpFile(Path path, int count) throws IOException {
        generateLgpFile(path, count, TestDataGenerator.DEFAULT_DATE_TIME);
    }

    public static void generateLgpFile(Path path, int count, LocalDateTime baseDateTime) throws IOException {
        if (count < 0) {
            throw new IllegalArgumentException("count must not be negative: " + count);
        }
        MockLogFileGenerator generator = create().withHeader(true);
        for (int i = 0; i < count; i++) {
            generator.addStandardEvent(new StandardEvent(
                    baseDateTime.plusSeconds(i), "N", 1, 1, 1, 1, "I", "Comment " + i
            ));
        }
        generator.generate(path);
    }
    
    private static final LocalDateTime EPOCH_1C = LocalDateTime.of(1, 1, 1, 0, 0);
    private static final int TRANSACTION_TIME_MULTIPLIER = 10000;

    /**
     * Calculates transaction date hex format.
     *
     * <p>1C uses epoch starting from 0001-01-01 with resolution of 1/10000 second.
     * Formula: (seconds from 0001-01-01) * 10000 -> uppercase hex.
     *
     * @param dateTime the date time to convert
     * @return hex string representation in 1C transaction format
     */
    public static String toTransactionDateHex(LocalDateTime dateTime) {
        Objects.requireNonNull(dateTime, "dateTime must not be null");
        long secondsFrom1CEpoch = Duration.between(EPOCH_1C, dateTime).getSeconds();
        return Long.toHexString(secondsFrom1CEpoch * TRANSACTION_TIME_MULTIPLIER).toUpperCase();
    }
}
