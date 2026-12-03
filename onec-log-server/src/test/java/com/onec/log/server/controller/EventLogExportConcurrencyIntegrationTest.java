package com.onec.log.server.controller;

import com.onec.log.core.CancellationToken;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.service.EventLogSearchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Проверяет то, ради чего лимит вводился: сколько бы выгрузок ни запросили одновременно, потоков
 * контейнера они займут не больше заданного числа, а лишние получают отказ немедленно.
 *
 * <p>Настоящий порт и сырые сокеты здесь не прихоть: и юнит-тест лимитера, и MockMvc проверяют
 * компоненты по отдельности, а исчерпание пула — свойство сборки целиком. Именно здесь видно, что
 * отбитый запрос отвечает и освобождает поток, а не встаёт в очередь ожидания слота.
 *
 * <p>Выгрузки-держатели остаются висеть внутри {@code exportBatched} до конца теста — это и есть
 * модель медленного хранилища из issue #77.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "onec.log.query.max-concurrent-exports=2")
class EventLogExportConcurrencyIntegrationTest {

    private static final int SLOTS = 2;

    @LocalServerPort
    private int port;

    @MockitoBean
    private EventLogSearchService searchService;

    private final CountDownLatch releaseExports = new CountDownLatch(1);
    private final List<Socket> openSockets = new ArrayList<>();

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

    @AfterEach
    void tearDown() {
        releaseExports.countDown();
        for (Socket socket : openSockets) {
            try {
                socket.close();
            } catch (Exception _) {
                // сокет держателя мог закрыться сам — на исход теста это уже не влияет
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void exportBeyondTheConfiguredConcurrencyIsRefusedInsteadOfHoldingAThread() throws Exception {
        CountDownLatch exportsStarted = new CountDownLatch(SLOTS);
        doAnswer(invocation -> {
            exportsStarted.countDown();
            releaseExports.await();
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));

        for (int i = 0; i < SLOTS; i++) {
            openSockets.add(sendExportRequest());
        }
        assertThat(exportsStarted.await(20, TimeUnit.SECONDS))
                .as("обе выгрузки должны были занять слоты, иначе тест проверяет не ту ветку")
                .isTrue();

        Socket beyondLimit = sendExportRequest();
        openSockets.add(beyondLimit);
        String response = readHeaders(beyondLimit);

        assertThat(response)
                .as("выгрузка сверх лимита обязана получить отказ, а не встать в очередь за слотом")
                .contains("HTTP/1.1 503");
        assertThat(response)
                .as("клиенту нужна подсказка, что запрос имеет смысл повторить")
                .contains("Retry-After:");
        assertThat(response)
                .as("отказ до первого байта: заголовки выгрузки не должны протечь в ответ об ошибке")
                .doesNotContain("Content-Disposition");
    }

    /** Освободившийся слот обязан вернуться в оборот — иначе лимит превращался бы в одноразовый. */
    @SuppressWarnings("unchecked")
    @Test
    void slotIsReusableAfterTheExportCompletes() throws Exception {
        EventLogEntryDto entry = new EventLogEntryDto();
        entry.setComment("done");
        doAnswer(invocation -> {
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(6);
            consumer.accept(List.of(entry));
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));

        for (int i = 0; i < SLOTS + 1; i++) {
            try (Socket socket = sendExportRequest()) {
                assertThat(readHeaders(socket))
                        .as("последовательные выгрузки не должны исчерпывать слоты: запрос №%d", i + 1)
                        .contains("HTTP/1.1 200");
            }
        }
    }

    /** Отправляет запрос и возвращает сокет, не читая ответ: выгрузка-держатель его и не завершит. */
    private Socket sendExportRequest() throws Exception {
        String auth = Base64.getEncoder().encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));
        Socket socket = new Socket("localhost", port);
        socket.setSoTimeout(20_000);
        OutputStream out = socket.getOutputStream();
        out.write(("GET /api/events/export?format=json HTTP/1.1\r\n"
                + "Host: localhost:" + port + "\r\n"
                + "Authorization: Basic " + auth + "\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        return socket;
    }

    /**
     * Читает только заголовки. Тело намеренно не трогаем: у принятой выгрузки оно не завершится до
     * конца теста, и полное чтение подвесило бы проверку вместо того, чтобы её провалить.
     */
    private static String readHeaders(Socket socket) throws Exception {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder headers = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            headers.append(line).append('\n');
        }
        return headers.toString();
    }
}
