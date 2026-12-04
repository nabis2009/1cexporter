package com.onec.log.exporter.loki;

import com.onec.log.exporter.loki.proto.Logproto;
import com.onec.log.exporter.logstash.LogstashCursorStorage;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LokiPayloadLimitsTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static EventLogItem makeItem(long id, LocalDateTime ts, String data, String comment) {
        return TestDataGenerator.builder()
                .id(id)
                .dateTime(ts)
                .severity(Severity.INFORMATION)
                .application("Конфигуратор")
                .event("Данные.Изменение")
                .transactionStatus(TransactionStatus.COMMITTED)
                .transactionDateTime(ts)
                .transactionNumber(id)
                .data(data)
                .comment(comment)
                .dataPresentation("Представление")
                .mainPort(1560)
                .addPort(0)
                .build();
    }

    @Test
    @DisplayName("JSON builder truncates oversized Cyrillic log line to fit <= maxLineBytes as valid JSON")
    void jsonBuilderTruncatesOversizedLine() throws Exception {
        String hugeCyrillic = "Кириллица \"кавычки\" \n перенос ".repeat(15_000);
        EventLogItem item = makeItem(42L, LocalDateTime.of(2025, 9, 11, 12, 0, 0), hugeCyrillic, "Комментарий");

        int limit = 4096;
        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "erp_prod", "qual1", limit);
        JsonNode root = MAPPER.readTree(payload);
        String line = root.path("streams").get(0).path("values").get(0).get(1).asString();

        byte[] lineBytes = line.getBytes(StandardCharsets.UTF_8);
        assertTrue(lineBytes.length <= limit,
                "Serialized log line must fit within maxLineBytes (" + lineBytes.length + " > " + limit + ")");

        JsonNode parsedLine = MAPPER.readTree(line);
        assertEquals(42L, parsedLine.path("id").asLong());
        assertTrue(parsedLine.path("truncated").asBoolean());
        assertTrue(parsedLine.path("data").asString().endsWith(LokiPayloadUtils.TRUNCATED_SUFFIX));
        assertEquals("Комментарий", parsedLine.path("comment").asString());
        assertFalse(line.contains("\uFFFD"), "UTF-8 truncation must not split multibyte characters");
    }

    @Test
    @DisplayName("Protobuf builder truncates oversized log line consistently with JSON builder")
    void protobufBuilderTruncatesOversizedLine() throws Exception {
        String hugeData = "Данные_1С_".repeat(40_000);
        EventLogItem item = makeItem(7L, LocalDateTime.of(2025, 9, 11, 12, 0, 0), hugeData, "Ок");

        int limit = 8192;
        byte[] protoBytes = LokiProtoPayloadBuilder.buildProtobufPayload(List.of(item), "erp_prod", "qual1", limit);
        Logproto.PushRequest req = Logproto.PushRequest.parseFrom(protoBytes);
        String line = req.getStreams(0).getEntries(0).getLine();

        assertTrue(line.getBytes(StandardCharsets.UTF_8).length <= limit);
        JsonNode parsedLine = MAPPER.readTree(line);
        assertEquals(7L, parsedLine.path("id").asLong());
        assertTrue(parsedLine.path("truncated").asBoolean());
        assertFalse(line.contains("\uFFFD"));
    }

    @Test
    @DisplayName("Small log lines are never modified or marked truncated")
    void smallLineIsUntouched() throws Exception {
        EventLogItem item = makeItem(1L, LocalDateTime.of(2025, 9, 11, 12, 0, 0), "ok", "note");
        byte[] payload = LokiPayloadBuilder.buildPushPayload(List.of(item), "db", "q", 4096);
        JsonNode root = MAPPER.readTree(payload);
        String line = root.path("streams").get(0).path("values").get(0).get(1).asString();
        JsonNode parsedLine = MAPPER.readTree(line);

        assertFalse(parsedLine.has("truncated"));
        assertEquals("ok", parsedLine.path("data").asString());
    }

    @Test
    @DisplayName("splitIntoByteBoundedChunks splits large batch sequentially preserving order")
    void splitIntoByteBoundedChunksPreservesOrder() {
        List<EventLogItem> items = new ArrayList<>();
        LocalDateTime base = LocalDateTime.of(2025, 9, 11, 12, 0, 0);
        String payload = "x".repeat(500);
        for (int i = 0; i < 20; i++) {
            items.add(makeItem(i + 1L, base.plusSeconds(i), payload, ""));
        }

        List<List<EventLogItem>> chunks = LokiPayloadUtils.splitIntoByteBoundedChunks(items, 5000, 240_000);
        assertTrue(chunks.size() > 1, "Expected multiple chunks");

        List<EventLogItem> flattened = chunks.stream().flatMap(List::stream).toList();
        assertEquals(items.size(), flattened.size());
        for (int i = 0; i < items.size(); i++) {
            assertEquals(i + 1L, flattened.get(i).getId());
        }
    }

    @Test
    @DisplayName("LokiStorage sends byte-bounded chunks sequentially as separate HTTP POST requests")
    @SuppressWarnings("unchecked")
    void lokiStorageSendsMultipleChunksSequentially(@TempDir Path tempDir) throws Exception {
        LokiNode node = new LokiNode();
        node.setHost("http://localhost:3100");
        LokiStorageSettings settings = new LokiStorageSettings();
        settings.setDatabaseName("erp_prod");
        settings.setStorageQualifier("qual1");
        settings.setCompressionType(CompressionType.NONE);
        settings.setNodes(List.of(node));
        settings.setMaxBatchBytes(4096);
        settings.setMaxLineBytes(240_000);

        HttpClient httpClient = mock(HttpClient.class);
        AtomicInteger postCount = new AtomicInteger();
        HttpResponse<String> okResponse = mock(HttpResponse.class);
        when(okResponse.statusCode()).thenReturn(204);
        when(httpClient.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(_ -> {
                    postCount.incrementAndGet();
                    return CompletableFuture.completedFuture(okResponse);
                });

        var cursorStorage = new LogstashCursorStorage(tempDir.resolve("cursor.json"), null, null, 1, 10, 1);
        try (var storage = new LokiStorage(settings, cursorStorage, null, null, httpClient, node)) {
            List<EventLogItem> items = new ArrayList<>();
            LocalDateTime base = LocalDateTime.of(2025, 9, 11, 12, 0, 0);
            for (int i = 0; i < 15; i++) {
                items.add(makeItem(i + 1L, base.plusSeconds(i), "A".repeat(400), "c"));
            }

            storage.writeEventLogDataAsync(items).get();
            assertTrue(postCount.get() >= 3, "Expected >= 3 sequential HTTP POST chunks, got " + postCount.get());
        }
    }
}
