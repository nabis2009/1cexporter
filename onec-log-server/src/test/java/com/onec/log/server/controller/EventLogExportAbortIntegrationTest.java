package com.onec.log.server.controller;

import com.onec.log.core.exception.StorageException;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.service.EventLogSearchService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Проверяет то, чего не видят ни юнит-тесты контроллера, ни MockMvc: что именно получает клиент
 * на проводе, когда выгрузка обрывается после отправки заголовков.
 *
 * <p>MockMvc не рвёт соединение и не сериализует chunked-кодирование — он показывает максимум,
 * что из контроллера вылетело исключение. Здесь настоящий порт и сырой сокет.
 *
 * <p>Именно этот тест показал, что обрыв на уровне транспорта недостижим: проброшенное из
 * контроллера исключение контейнер обрабатывает штатно и ответ всё равно завершает корректно,
 * дословляя терминирующий chunk {@code 0\r\n\r\n}. Поэтому признак неполноты живёт в теле —
 * незакрытый JSON-массив и строка-сентинел в CSV, — и тест закрепляет именно это.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EventLogExportAbortIntegrationTest {

    @LocalServerPort
    private int port;

    /**
     * Свой users-file на прогон.
     *
     * <p>Без него тест опирался бы на общий {@code 1cexporter-test-users.json} во временном
     * каталоге: файл переживает сборки, и все, кто его трогает, оказываются связаны. Здесь
     * зависимость особенно неявная — тест ходит под бутстрапным admin/admin и упал бы на
     * {@code contains("HTTP/1.1 200")}, если бы кто-то сменил там пароль или заблокировал
     * учётную запись подбором. Соседние интеграционные тесты
     * ({@code ActuatorSessionAuthIntegrationTest}, {@code LoginLockoutIntegrationTest}) от этой
     * связи уже ушли тем же способом.
     */
    @DynamicPropertySource
    static void isolatedUsersFile(DynamicPropertyRegistry registry) throws IOException {
        Path directory = Files.createTempDirectory("export-abort-it");
        directory.toFile().deleteOnExit();
        registry.add("onec.log.security.users-file", () -> directory.resolve("users.json").toString());
    }

    @MockitoBean
    private EventLogSearchService searchService;

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        Configuration configuration() {
            return mock(Configuration.class);
        }

        @Bean
        @Primary
        ExportersManager exportersManager() {
            return mock(ExportersManager.class);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void jsonExportFailingMidStreamLeavesArrayUnclosed() throws Exception {
        // Первый батч заведомо больше буфера ответа (по умолчанию 8 КБ), чтобы заголовки успели
        // уйти клиенту: без этого отказ попал бы в обычную ветку mapToResponseStatus.
        List<EventLogEntryDto> bigBatch = IntStream.range(0, 400)
                .mapToObj(i -> {
                    EventLogEntryDto dto = new EventLogEntryDto();
                    dto.setComment("x".repeat(200) + i);
                    return dto;
                })
                .toList();

        doAnswer(invocation -> {
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(5);
            consumer.accept(bigBatch);
            throw new StorageException("backend died mid-export");
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));

        String raw = rawGet("/api/events/export?format=json");

        assertThat(raw)
                .as("заголовки должны были уйти до отказа, иначе тест проверяет не ту ветку")
                .contains("HTTP/1.1 200")
                .contains("Transfer-Encoding: chunked");

        String body = raw.substring(raw.indexOf("\r\n\r\n") + 4);
        assertThat(body)
                .as("массив не должен быть закрыт — незавершённый JSON и есть сигнал обрыва")
                .doesNotContain("]");
        assertThat(body)
                .as("успевшие уйти данные должны остаться в теле")
                .contains("{\"");
        // GlobalExceptionHandler ловит проброшенное исключение последним рубежом и раньше
        // дописывал объект ошибки прямо в оборванный массив — побочный хвост, которого нет
        // ни в контракте, ни в docs/API.md.
        assertThat(body)
                .as("в закоммиченный ответ не должно дописываться тело ошибки")
                .doesNotContain("Internal server error");
    }

    /**
     * У CSV нет структурного терминатора, поэтому обрыв выражается строкой-сентинелом:
     * усечённый CSV сам по себе неотличим от полного.
     */
    @SuppressWarnings("unchecked")
    @Test
    void csvExportFailingMidStreamWritesAbortSentinel() throws Exception {
        List<EventLogEntryDto> bigBatch = IntStream.range(0, 400)
                .mapToObj(i -> {
                    EventLogEntryDto dto = new EventLogEntryDto();
                    dto.setComment("y".repeat(200) + i);
                    return dto;
                })
                .toList();

        doAnswer(invocation -> {
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(5);
            consumer.accept(bigBatch);
            throw new StorageException("backend died mid-export");
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));

        String raw = rawGet("/api/events/export?format=csv");

        assertThat(raw).contains("HTTP/1.1 200");
        assertThat(raw)
                .as("клиент обязан увидеть, что выгрузка неполная")
                .contains("#ERROR: export aborted before completion");
        assertThat(raw)
                .as("тело ошибки в text/csv не сериализуется и раньше давало вторую "
                        + "необработанную ошибку в логе")
                .doesNotContain("Internal server error");
    }

    /** Сырой HTTP-запрос: нужен именно необработанный поток, любой HTTP-клиент его уже нормализует. */
    private String rawGet(String path) throws Exception {
        String auth = Base64.getEncoder().encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(20_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Authorization: Basic " + auth + "\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            StringBuilder response = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                int c;
                while ((c = reader.read()) != -1) {
                    response.append((char) c);
                }
            } catch (IOException _) {
                // Обрыв соединения — ожидаемый исход, читаем то, что успело прийти
            }
            return response.toString();
        }
    }
}
