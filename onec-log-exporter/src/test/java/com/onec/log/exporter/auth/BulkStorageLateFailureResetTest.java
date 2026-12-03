package com.onec.log.exporter.auth;

import com.onec.log.exporter.util.IndexGroupingUtils.IndexBatch;
import com.onec.log.model.EventLogItem;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * GitLab #122: запись, чей bulk-запрос упал на прежнем клиенте, сбрасывает этот клиент, а не текущий.
 *
 * <p>Экспортёр и replay пишут в одно хранилище одновременно. Оба запроса ушли на клиент X, и сначала упал
 * один: его запись сбросила X, подключилась заново (Y) и дописала. Второй запрос упал позже — его ответ шёл
 * дольше. Прежде запоздавшая запись переподключалась сама: закрывала Y, на котором уже шли чужие запросы, и
 * подключалась ещё раз (Z). У пробного вызова circuit breaker такой обрыв мог снова разомкнуть breaker.
 *
 * <p>Бэкенд — заглушка над {@link AbstractBulkStorage}: путь повтора общий у ES и OS, а исход каждого
 * bulk-запроса тест держит в руках.
 *
 * <p>Разбор #122 (Q26) просил проверить сброс по идентичности на уровне хранилища на Logstash, но на нём
 * сценарий не воспроизводится. Отправка Logstash в сокет сериализована {@code writeLock} и падает сразу.
 * Чтобы неудача на прежнем соединении пришла после того, как другой писатель подключился заново, нужен хук в
 * окне между подключением и {@code writeLock}, а его нет. Loki не годится тоже: {@code HttpClient.close()}
 * ждёт запросов в полёте. Logstash сбрасывает соединение тем же {@code ConnectionManager.resetClient}, и его
 * поведение при запоздавшем сбросе проверяет {@code ConnectionManagerTest}.
 */
@DisplayName("ES/OS — запоздавшая неудача сбрасывает свой клиент, а не новый (#122)")
class BulkStorageLateFailureResetTest {

    @Test
    @Timeout(30)
    @DisplayName("Запоздавшая неудача на прежнем клиенте: новый клиент остаётся, лишнего подключения нет")
    void lateFailureOnOldClientLeavesFreshClient() throws Exception {
        var storage = new ScriptedBulkStorage();
        try (storage) {
            List<EventLogItem> batch = TestDataGenerator.generateBatch(2);
            Object preConnected = storage.clientOfRequest(0);

            // A: bulk на X ждёт ответа.
            var slow = CompletableFuture.supplyAsync(() -> storage.writeEventLogDataAsync(batch))
                    .thenCompose(f -> f);
            await().atMost(5, TimeUnit.SECONDS).until(() -> storage.requests() == 1);

            // B: bulk на X падает сразу; запись сбрасывает X, подключается заново (Y) и дописывает.
            storage.writeEventLogDataAsync(batch).get(10, TimeUnit.SECONDS);
            Object fresh = storage.clientOfRequest(2);

            // Ответ A приходит отказом соединения — уже после того, как B переподключился.
            storage.slowResponse.completeExceptionally(new IOException("connection reset"));
            slow.get(10, TimeUnit.SECONDS);

            assertEquals(1, storage.connections.get(), "после сброса X подключение одно — Y");
            assertEquals(List.of(preConnected), storage.closedClients, "закрыт только X");
            assertSame(fresh, storage.clientOfRequest(3), "повтор A идёт на Y, а не на новом подключении");
        }
    }

    /**
     * Заглушка, у которой исход каждого bulk-запроса задан заранее: первый ждёт {@link #slowResponse}, второй
     * падает сразу, остальные принимаются. Клиенты — простые объекты; заглушка помнит, на каком ушёл каждый
     * запрос и какие закрыты.
     */
    private static final class ScriptedBulkStorage extends FakeBulkStorage {

        private final CompletableFuture<BulkResult> slowResponse = new CompletableFuture<>();
        private final List<Object> requestClients = new CopyOnWriteArrayList<>();
        private final List<Object> closedClients = new CopyOnWriteArrayList<>();
        private final AtomicInteger connections = new AtomicInteger();

        ScriptedBulkStorage() {
            super(settings(), NOPLogger.NOP_LOGGER);
        }

        private static AbstractStorageSettings settings() {
            AbstractStorageSettings s = new AbstractStorageSettings() {};
            s.setMaximumRetries(3);
            s.setRetryBaseDelayMs(20);
            s.setMaxRetryTimeout(Duration.ofSeconds(1));
            return s;
        }

        int requests() {
            return requestClients.size();
        }

        /** Клиент, на котором ушёл запрос с этим номером; номер 0 до первого запроса — подключённый заранее. */
        Object clientOfRequest(int index) {
            return index < requestClients.size() ? requestClients.get(index) : connectionManager.getClient();
        }

        @Override
        protected CompletableFuture<BulkResult> executeBulk(Object connected, IndexBatch batch) {
            requestClients.add(connected);
            return switch (requestClients.size()) {
                case 1 -> slowResponse;
                case 2 -> CompletableFuture.failedFuture(new IOException("connection reset"));
                default -> CompletableFuture.completedFuture(new BulkResult(false, List.of()));
            };
        }

        @Override
        protected Object connectToNodes(List<com.onec.log.exporter.opensearch.OpenSearchNode> nodes,
                                        Duration maxRetryTimeout, AtomicInteger nodeIndex, String indexName) {
            connections.incrementAndGet();
            return new Object();
        }

        @Override
        protected void closeConnectedClient(Object client) {
            closedClients.add(client);
        }
    }
}
