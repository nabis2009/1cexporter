package com.onec.log.server.config;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.OnecLogServerApplication;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.service.EventLogSearchService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pins {@code server.shutdown=graceful}: a response already on the wire must survive the shutdown
 * that starts underneath it.
 *
 * <p>The application is bootstrapped by hand rather than through {@code @SpringBootTest}. The test
 * closes the context as its subject, and a context closed mid-test is no longer usable by the
 * TestContext framework — its listeners try to restart it afterwards and fail. Same reason and same
 * shape as {@code LifecycleTimeoutEnvironmentPostProcessorTest#isAppliedOnRealApplicationBootstrap}
 * in the starter.
 */
class GracefulShutdownIntegrationTest {

    /**
     * Must exceed Tomcat's own patience, otherwise the test passes with {@code immediate} too and
     * pins nothing: {@code AbstractEndpoint.executorTerminationTimeoutMillis} defaults to 5000 ms
     * (plus {@code StandardContext.unloadDelay}, 2000 ms), so a shorter request finishes even when
     * the connector is torn down without a drain.
     */
    private static final Duration EXPORT_STALL = Duration.ofSeconds(8);

    /** Released by the stalling export as soon as the first batch is on the wire. */
    private static final CountDownLatch EXPORT_STARTED = new CountDownLatch(1);

    /** Пауза на каждый запрос к хранилищу-моку: задаёт гранулярность отмены в {@link #inFlightExportStopsOnShutdown()}. */
    private static final Duration BATCH_DELAY = Duration.ofMillis(300);

    /** Поднимается, как только настоящая выгрузка впервые дошла до хранилища. */
    private static final CountDownLatch STORAGE_QUERIED = new CountDownLatch(1);

    /**
     * Guards the shipped default. The behavioural test below runs on its own property set — it has
     * to, because {@code src/test/resources/application.properties} shadows the module's main file
     * (Boot resolves a single {@code classpath:/application.properties} and test classes come first
     * on the classpath) — so it would stay green even if the shipped file lost the line. Reading the
     * file is the only way to pin what users actually get; Surefire runs with the module directory
     * as the working directory. Same split as in {@code SessionCookieSecurityTest}.
     */
    @Test
    void shippedConfigurationEnablesGracefulShutdown() throws IOException {
        String shipped = Files.readString(Path.of("src/main/resources/application.properties"));

        assertThat(shipped)
                .as("graceful must be the shipped default")
                .contains("server.shutdown=graceful");
    }

    /**
     * Starts a streaming export, closes the context while it is mid-flight and requires the client
     * to still receive a complete response.
     *
     * <p><b>Что именно здесь измеряется.</b> Выгрузка подменена моком, который не смотрит на
     * {@link com.onec.log.core.CancellationToken} и потому не прекращается на остановке. Это
     * намеренно: тест пиннит дренаж контейнера ({@code server.shutdown=graceful}), а не поведение
     * сервиса. С настоящим {@code EventLogSearchService} долгая выгрузка на остановке обрывается
     * с признаком неполноты — это пиннит {@link #inFlightExportStopsOnShutdown()}.
     *
     * <p>Verified to fail with {@code immediate}: the client dies after ~4 s with
     * {@code IOException: chunked transfer encoding, state: READING_LENGTH} caused by
     * {@code EOFException: EOF reached while reading} — the connector goes down under the response.
     * A truncated body (no closing bracket) is the other possible shape of that failure.
     */
    @Test
    void inFlightExportSurvivesContextClose() throws Exception {
        try (ConfigurableApplicationContext context = bootstrap()) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();

            CompletableFuture<HttpResponse<String>> response = exportAsync(port);

            assertThat(EXPORT_STARTED.await(10, TimeUnit.SECONDS))
                    .as("the servlet must be busy before the shutdown starts, otherwise nothing is drained")
                    .isTrue();

            context.close();

            // Explicit timeout: a drain that never ends must fail the test, not hang the build.
            HttpResponse<String> completed = response.get(30, TimeUnit.SECONDS);

            assertThat(completed.statusCode()).isEqualTo(200);
            assertThat(completed.body())
                    .as("the response must arrive whole — both batches and a closed array")
                    .contains("first-batch")
                    .contains("second-batch")
                    .endsWith("]");
        }
    }

    /**
     * Тот же обрыв, но с настоящим {@code EventLogSearchService}: проверяет, что флаг доезжает от
     * {@link org.springframework.context.event.ContextClosedEvent} через
     * {@code ShutdownCancellationToken} до цикла выгрузки.
     *
     * <p>Красноту доказывает <b>время</b>, а не форма тела. Без отмены выгрузка не прекращается
     * сама: хранилище-мок отдаёт бесконечную выборку, дренаж упирается в
     * {@code spring.lifecycle.timeout-per-shutdown-phase} (40 с), после чего соединение рвётся —
     * тело тоже окажется незакрытым, поэтому одна проверка «не заканчивается на ]» позеленела бы
     * и на старом коде. Ответ обязан прийти за считанные секунды после {@code close()}.
     */
    @Test
    void inFlightExportStopsOnShutdown() throws Exception {
        try (ConfigurableApplicationContext context = bootstrapWithStallingStorage()) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();

            CompletableFuture<HttpResponse<String>> response = exportAsync(port);

            assertThat(STORAGE_QUERIED.await(10, TimeUnit.SECONDS))
                    .as("выгрузка должна идти к моменту остановки, иначе отменять нечего")
                    .isTrue();

            long closedAt = System.nanoTime();
            context.close();

            HttpResponse<String> completed = response.get(10, TimeUnit.SECONDS);
            Duration afterClose = Duration.ofNanos(System.nanoTime() - closedAt);

            assertThat(afterClose)
                    .as("отмена срабатывает на границе пакета, а не по истечении окна дренажа")
                    .isLessThan(Duration.ofSeconds(5));
            assertThat(completed.statusCode())
                    .as("заголовки ушли до остановки, статус уже не изменить")
                    .isEqualTo(200);
            assertThat(completed.body())
                    .as("незакрытый массив — единственный доступный клиенту признак неполноты")
                    .doesNotEndWith("]");
        }
    }

    private ConfigurableApplicationContext bootstrapWithStallingStorage() {
        return new SpringApplicationBuilder()
                .sources(OnecLogServerApplication.class, StallingStorage.class)
                .properties(
                        "server.port=0",
                        "server.shutdown=graceful",
                        // Иначе в контексте два @Primary EventLogQueryService: стартерный и мок.
                        // Здесь нужен ровно один — тот, чья выборка не кончается.
                        "spring.autoconfigure.exclude=com.onec.log.starter.QueryServiceAutoConfiguration")
                .run();
    }

    private ConfigurableApplicationContext bootstrap() {
        return new SpringApplicationBuilder()
                .sources(OnecLogServerApplication.class, StallingExport.class)
                .properties(
                        "server.port=0",
                        "server.shutdown=graceful")
                .run();
    }

    private CompletableFuture<HttpResponse<String>> exportAsync(int port) {
        String auth = Base64.getEncoder().encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/events/export?format=json"))
                .timeout(EXPORT_STALL.plusSeconds(20))
                .header("Authorization", "Basic " + auth)
                .GET()
                .build();

        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    /** Mocks that keep the context light: the manager is never started, the export stalls on demand. */
    @TestConfiguration(proxyBeanMethods = false)
    static class StallingExport {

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

        @SuppressWarnings("unchecked")
        @Bean
        @Primary
        EventLogSearchService searchService() {
            EventLogSearchService service = mock(EventLogSearchService.class);
            doAnswer(invocation -> {
                Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(6);
                consumer.accept(List.of(entry("first-batch")));
                EXPORT_STARTED.countDown();
                // Not swallowing the interrupt is part of the contract: an immediate shutdown kills
                // the worker with shutdownNow(), and a caught-and-ignored InterruptedException would
                // let the export finish anyway, making the mutation run measure the wrong thing.
                Thread.sleep(EXPORT_STALL);
                consumer.accept(List.of(entry("second-batch")));
                return null;
            }).when(service).exportBatched(
                    isNull(), isNull(), isNull(), isNull(), isNull(),
                    any(CancellationToken.class), any(Consumer.class));
            return service;
        }

        private static EventLogEntryDto entry(String marker) {
            EventLogEntryDto dto = new EventLogEntryDto();
            dto.setComment(marker);
            return dto;
        }
    }

    /**
     * Настоящий {@code EventLogSearchService} поверх хранилища, выборка которого не кончается.
     *
     * <p>{@code hasMore()} истинно всегда ({@code totalCount} = {@link Long#MAX_VALUE}), поэтому
     * выгрузка идёт до потолка {@code max-export-records} — миллион пакетов по {@link #BATCH_DELAY}
     * каждый. Остановить её может только отмена.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class StallingStorage {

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

        @Bean
        @Primary
        EventLogQueryService queryService() {
            EventLogQueryService storage = mock(EventLogQueryService.class);
            when(storage.searchEvents(any())).thenAnswer(invocation -> {
                STORAGE_QUERIED.countDown();
                Thread.sleep(BATCH_DELAY.toMillis());
                return CompletableFuture.completedFuture(
                        new EventLogSearchResult(List.of(item()), Long.MAX_VALUE, 0, 1000));
            });
            return storage;
        }

        private static EventLogItem item() {
            return new EventLogItem(
                    "test.lgp", 100, 50, 1,
                    LocalDateTime.of(2024, 1, 15, 10, 30, 0),
                    TransactionStatus.COMMITTED,
                    LocalDateTime.of(2024, 1, 15, 10, 29, 0),
                    42,
                    "user-uuid-123",
                    "Admin",
                    "SERVER-01",
                    "BackgroundJob",
                    1001,
                    "_$Data$_.Post",
                    Severity.ERROR,
                    "Test comment",
                    "meta-uuid-456",
                    "Document.SalesOrder",
                    "Some data",
                    "Data presentation",
                    "app-server",
                    1541, 1560, 99);
        }
    }
}
