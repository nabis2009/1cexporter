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
import java.util.Locale;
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
        // Real 1C .lgp writes scalar tokens (date, status, transaction hex pair, severity)
        // unquoted, and quotes only free-text fields (comment, data presentation).
        BracketsNodeBuilder builder = BracketsNodeBuilder.root()
            .addUnquoted(event.date().format(DATE_FORMATTER)) // 0: Date
            .addUnquoted(event.transactionStatus()) // 1: Status
            .addNode(b -> b // 2: Transaction Data
                .addUnquoted(toTransactionDateHex(event.date())) // DateHex
                .add(0) // NumberHex (simplified)
            )
            .add(event.userRefId()) // 3: User
            .add(event.computerRefId()) // 4: Computer
            .add(event.appRefId()) // 5: App
            .add(0) // 6: Connection
            .add(event.eventRefId()) // 7: Event
            .addUnquoted(event.severity()) // 8: Severity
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

    /**
     * Appends complete events to an existing {@code .lgp}, the way 1C keeps writing into a file it
     * has already rotated away from.
     *
     * <p>{@link #generate(Path)} truncates, so it cannot express "the tail arrived later" — the
     * scenario the rotation drain exists for. Events are separated by a comma that belongs to the
     * <em>preceding</em> one, so the separator is written before the new node.
     *
     * @param path         existing .lgp file
     * @param count        number of events to append
     * @param baseDateTime timestamp of the first appended event; subsequent ones are one second apart
     * @throws IOException if the file cannot be written
     */
    public static void appendLgpEvents(Path path, int count, LocalDateTime baseDateTime) throws IOException {
        if (count <= 0) {
            return;
        }
        MockLogFileGenerator generator = create().withHeader(false).withGuidBlock(null);
        for (int i = 0; i < count; i++) {
            generator.addStandardEvent(new StandardEvent(
                    baseDateTime.plusSeconds(i), "N", 1, 1, 1, 1, "I", "Appended " + i
            ));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < generator.rawEvents.size(); i++) {
            sb.append(",\n").append(generator.rawEvents.get(i));
        }
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);
    }

    /**
     * Appends the opening half of an event and stops mid-node.
     *
     * <p>Reproduces what a reader sees while 1C is in the middle of writing a record: the parser
     * consumes the bytes into its incomplete-node buffer and reports "nothing readable", while the
     * byte position has already advanced to the end of the file. Any "is the file finished?" check
     * based on position versus size answers yes here — wrongly.
     *
     * @param path existing .lgp file
     * @throws IOException if the file cannot be written
     */
    public static void appendPartialLgpEvent(Path path) throws IOException {
        Files.writeString(path,
                ",\n{20240115104500,N,{244A134761A80,0},1,1,1,0,1,I,\"partial",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
    }

    /**
     * Writes the remaining half of the event started by {@link #appendPartialLgpEvent(Path)},
     * turning it into a single valid record with the comment {@code "partial tail"}.
     *
     * @param path the same file the partial event was appended to
     * @throws IOException if the file cannot be written
     */
    public static void completePartialLgpEvent(Path path) throws IOException {
        Files.writeString(path, " tail\",0,{},\"\",0,0,0,0}",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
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
        return Long.toHexString(secondsFrom1CEpoch * TRANSACTION_TIME_MULTIPLIER).toUpperCase(Locale.ROOT);
    }
}
