# Extension Points

Точки расширения 1cexporter для добавления новых источников данных, хранилищ и метрик.

Все SPI разделены на три группы:

- **Core API** (`onec-log-core`) — интерфейсы для чтения логов и записи в хранилище.
- **Parser / Converter** (`onec-log-parser`, `onec-log-converter`) — SPI для парсинга и разрешения ссылок.
- **Manager** (`onec-log-manager`) — фабрика хранилищ.

Подключение реализаций — через Spring `@Bean` / auto-configuration (см. `onec-log-spring-boot-starter`). Все приложения проекта, включая `onec-log-cli`, построены на Spring Boot; native-образ CLI — это Spring Boot native build (рефлексия регистрируется через `META-INF/native-image`, не через `ServiceLoader`).

---

## 1. `EventLogWriter` — кастомное хранилище

Пакет: `com.onec.log.core`

Пишет батчи `EventLogItem` в целевую систему (at-least-once). Реализация должна персистить позицию курсора после успешной записи — для crash-recovery.

### Контракт

```java
public interface EventLogWriter extends AutoCloseable {
    CompletableFuture<Void> writeEventLogDataAsync(@NotNull List<EventLogItem> entities);
}
```

### Пример: Kafka writer

```java
public class KafkaEventLogWriter implements EventLogWriter {
    private final KafkaProducer<String, String> producer;
    private final String topic;

    public KafkaEventLogWriter(KafkaProducer<String, String> producer, String topic) {
        this.producer = producer;
        this.topic = topic;
    }

    @Override
    public CompletableFuture<Void> writeEventLogDataAsync(List<EventLogItem> entities) {
        return CompletableFuture.runAsync(() -> {
            for (EventLogItem item : entities) {
                producer.send(new ProducerRecord<>(topic, String.valueOf(item.getId()), toJson(item)));
            }
            producer.flush();
        }, Executors.newVirtualThreadPerTaskExecutor());
    }

    @Override
    public void close() { producer.close(); }
}
```

### Подключение (Spring Boot)

```java
@Bean
@ConditionalOnProperty("onec.log.kafka.enabled")
public EventLogWriter kafkaWriter(KafkaProperties props) {
    return new KafkaEventLogWriter(buildProducer(props), props.getTopic());
}
```

Реальные примеры: `LokiStorage`, `AlloyStorage`, `VictoriaLogsStorage` в `onec-log-exporter`.

> Для нового HTTP- или bulk-backend'а не реализуйте `EventLogWriter` с нуля — наследуйтесь
> от базовых классов в `onec-log-exporter/.../auth/`: `AbstractHttpStorage<N,C>`
> (HTTP JSON, как Logstash/Loki/Alloy/VictoriaLogs) или `AbstractBulkStorage<N,C>`
> (Bulk API, как Elasticsearch/OpenSearch). Они уже включают аутентификацию
> (`AuthenticationType`: NONE/BASIC/API_KEY/BEARER), circuit breaker, retry и
> управление соединениями.

---

## 2. `EventLogReader` + `EventLogReaderFactory` — кастомный источник

Пакет: `com.onec.log.core`

`EventLogReader` — последовательное чтение `EventLogItem` из источника. `EventLogReaderFactory` создаёт ридер с резюмируемой позицией.

### Контракт

```java
public interface EventLogReader extends AutoCloseable {
    @Nullable EventLogItem readNextEventLogItem(@NotNull CancellationToken cancellationToken);
    @Nullable String getLgpFileName();
}

public interface EventLogReaderFactory {
    EventLogReader createReader(EventLogExporterSettings settings, @Nullable EventLogPosition position);
}
```

### Пример: HTTP-based source

```java
public class HttpPullReader implements EventLogReader {
    private final HttpClient client;
    private final String url;

    @Override
    public EventLogItem readNextEventLogItem(CancellationToken token) {
        if (token.isCancelled()) return null;
        HttpResponse<String> resp = client.send(request(url), BodyHandlers.ofString());
        if (resp.statusCode() == 204) return null;
        return parse(resp.body());
    }

    @Override public String getLgpFileName() { return "http-stream"; }
    @Override public void close() { client.close(); }
}
```

Эталонная реализация для `.lgp` файлов: `LgpReader` + `LgfReader` в `onec-log-parser`.

---

## 3. `EventLogPositionReader` — хранение курсора

Пакет: `com.onec.log.core`

Отвечает за чтение последней сохранённой позиции в backend. Обычно совмещается с `EventLogWriter` в одном классе.

```java
public interface EventLogPositionReader {
    CompletableFuture<EventLogPosition> readEventLogPositionAsync();
}
```

Реальные реализации: `ClickHouseStorage` (JDBC-таблица `cursor`), `LogstashCursorStorage` (JSON-файл).

---

## 4. `EventLogQueryService` — кастомный query backend

Пакет: `com.onec.log.core`

Для web-сервера — поиск событий по критериям (datetime range, user, severity, metadata и т.д.). Используется в `EventLogController`.

```java
public interface EventLogQueryService {
    CompletableFuture<EventLogSearchResult> searchEvents(@NotNull EventLogSearchCriteria criteria);
    CompletableFuture<Long> countEvents(@NotNull EventLogSearchCriteria criteria);
}
```

> Все операции асинхронны: реализация должна завершать future исключительно
> `StorageException` при сбое backend'а. В `countEvents` поля пагинации (`offset`, `limit`)
> игнорируются — используйте оптимизированный `COUNT(*)`.

Реальные реализации: `ClickHouseEventLogQueryService`, `ElasticSearchEventLogQueryService`, `OpenSearchEventLogQueryService`.

### Подключение

```java
@Bean
@ConditionalOnProperty("onec.log.kafka-search.enabled")
public EventLogQueryService kafkaSearch(KafkaStreamsConfig cfg) { ... }
```

`QueryServiceAutoConfiguration` применяет fallback-цепочку `ClickHouse > ES > OS`, так что кастомный провайдер должен явно переопределять `EventLogQueryService` bean через `@Primary` или `@ConditionalOnMissingBean`.

---

## 5. `EventLogReferenceProvider` — разрешение UUID → имя

Пакет: `com.onec.log.converter`

Используется в конвертере для раскрытия числовых ID-ссылок из .lgp в человекочитаемые
значения (пользователь, метаданные, компьютер, приложение, событие, сервер, порты).
Соответствия ID → значение хранятся в .lgf-файле.

Каждый метод принимает `(int id, CancellationToken token)`. Методы `resolveUser` /
`resolveMetadata` возвращают `ReferencedObject` (UUID + имя), остальные шесть возвращают
`String`. Контракт: при `id <= 0` возвращается пустой результат (пустая строка или
empty `ReferencedObject`); `token` не должен быть null (для операций без отмены —
`CancellationToken.NONE`).

```java
public interface EventLogReferenceProvider {
    @NotNull ReferencedObject resolveUser(int id, @NotNull CancellationToken token);
    @NotNull ReferencedObject resolveMetadata(int id, @NotNull CancellationToken token);
    @NotNull String resolveComputer(int id, @NotNull CancellationToken token);
    @NotNull String resolveApplication(int id, @NotNull CancellationToken token);
    @NotNull String resolveEvent(int id, @NotNull CancellationToken token);
    @NotNull String resolveServer(int id, @NotNull CancellationToken token);
    @NotNull String resolveMainPort(int id, @NotNull CancellationToken token);
    @NotNull String resolveAddPort(int id, @NotNull CancellationToken token);

    // Опциональные default-методы быстрого доступа к кешу (по умолчанию возвращают null):
    default @Nullable ReferencedObject tryCachedUser(int id) { return null; }
    default @Nullable ReferencedObject tryCachedMetadata(int id) { return null; }
    default @Nullable String tryCachedComputer(int id) { return null; }
    // ... аналогично для application/event/server/mainPort/addPort
}
```

Эталон: реализация создаётся как анонимный класс в
`LgpReader.createReferenceProvider(LgfReader)` (`onec-log-parser`); делегирует резолюцию
в `LgfReader`, где находятся Caffeine cache + StampedLock.

---

## 6. `ParserMetrics` — инструментация парсинга

Пакет: `com.onec.log.parser.reader`

SPI для сбора метрик парсинга LGP/LGF — распарсенные/пропущенные события, ожидание
блокировки, ошибки разбора и gauge'и кеша LGF. Длительности измеряются в миллисекундах.
No-op реализация по умолчанию — константа `ParserMetrics.NOOP` (не отдельный класс);
Micrometer-реализация подключается через auto-configuration.

```java
public interface ParserMetrics {
    void recordEventParsed(String lgpFileName, long durationMs);
    void recordEventSkipped(String lgpFileName);
    void registerCacheGauges(String lgfPath,
                             Supplier<Number> hitRateSupplier,
                             Supplier<Number> sizeSupplier,
                             Supplier<Number> evictionSupplier);

    // default no-op (для обратной совместимости):
    default void recordLockWait(String lgpFileName, long waitMs) {}
    default void recordParseError(String fileName, String reason) {}

    ParserMetrics NOOP = /* no-op implementation */;
}
```

### Подключение (Spring Boot)

```java
@Bean
@ConditionalOnMissingBean
@ConditionalOnBean(MeterRegistry.class)
ParserMetrics customParserMetrics(MeterRegistry registry) {
    return new MyParserMetrics(registry);
}
```

---

## 7. `StorageFactory` — фабрика писателей хранилищ

Пакет: `com.onec.log.manager`

Живой контракт расширения — **сингулярный** `createStorage(...)`: возвращает один `EventLogWriter` по имени БД, `storageId` и `storageQualifier` (per-exporter дискриминатор изоляции). Именно его вызывает `ExportersManager` для каждого экспортёра.

```java
public interface StorageFactory {
    EventLogWriter createStorage(String dataBaseName);
    default EventLogWriter createStorage(String dataBaseName, @Nullable String storageId) { ... }
    default EventLogWriter createStorage(String dataBaseName,
                                         @Nullable String storageId,
                                         @Nullable String storageQualifier) { ... }
}
```

**Мульти-backend делается НЕ фан-аутом.** Для нескольких одновременных backend'ов (например, ClickHouse + File) задайте список `storageIds` — `ExportersManager.startExporter` поднимает **отдельный изолированный экспортёр на каждый `storageId`**, у каждого свой `storageQualifier`, курсор, circuit breaker и spill-буфер (модель изоляции / gap-free RPO из 2.5).

> **Deprecated (удаление в 3.0):** `StorageFactory.createStorages(String, List<String>)` и возвращаемый им `CompositeEventLogWriter` помечены `@Deprecated(forRemoval = true)`. У метода нет продакшен-вызова, а фан-аут разделяет единую точку возобновления (минимальную позицию по всем backend'ам) — это регрессирует per-backend RPO. В новых фабриках не используйте; переопределяйте `createStorage(...)`.

### Переопределение

```java
@Bean
@Primary
public StorageFactory loadBalancingStorageFactory(...) { ... } // переопределяйте createStorage(...)
```

**Важно: `@Primary` не сочетается с включённым ClickHouse.** Стартерная фабрика
`clickHouseStorageFactory` сама помечена `@Primary`, а два `@Primary`-бина одного типа роняют
контекст (`NoUniqueBeanDefinitionException: more than one 'primary' bean found`). Это ограничение
существует с самого начала и не снимается в 2.8.

Начиная с 2.8 у стартерных фабрик есть `@Order` (ClickHouse 0, Elasticsearch 10, OpenSearch 20,
Logstash 30, Loki 40, Alloy 50, VictoriaLogs 60, File 70), и при нескольких включённых бэкендах
**без** `@Primary` экспорт детерминированно берёт фабрику с наименьшим порядком, а не падает.
Порядок при этом слабее `@Primary`, а не сильнее:

| Ваша фабрика | ClickHouse включён | Что выбирается |
| :--- | :--- | :--- |
| `@Primary` | да | **отказ старта** — выключите `onec.log.clickhouse.enabled` либо переопределите бин по имени |
| `@Primary` | нет | ваша фабрика |
| `@Order(-100)`, без `@Primary` | да | ClickHouse — `@Primary` сильнее `@Order` |
| `@Order(-100)`, без `@Primary` | нет | ваша фабрика |
| `@Bean("clickHouseStorageFactory")` | — | ваш бин **заменяет** стартерный (у того стоит `@ConditionalOnMissingBean(name = ...)`); `@Primary` при необходимости ставьте сами |

Если включено больше одного бэкенда, стартер пишет WARN с перечислением кандидатов, именем
выбранной фабрики и механизмом выбора (`@Primary` или `@Order`).

---

## Native Image / GraalVM

`onec-log-cli` — это Spring Boot-приложение (`OnecLogCliApplication` помечен
`@SpringBootApplication` и запускается через `SpringApplication.run`), а его native-образ
собирается как Spring Boot native build. Соответственно реализации SPI подключаются так
же, как и в обычном приложении — через Spring `@Bean` / auto-configuration; `ServiceLoader`
и `META-INF/services` в проекте не используются.

При сборке native-образа убедитесь, что типы вашей реализации, которым нужна рефлексия
(например, классы, сериализуемые Jackson), зарегистрированы в конфигурации
`META-INF/native-image` (см. `onec-log-cli/src/main/resources/META-INF/native-image/...`)
либо через `RuntimeHintsRegistrar` из Spring.

## Тестирование SPI

Для собственного `EventLogWriter`:

```java
class MyWriterTest {
    @Test
    void atLeastOnceDelivery() throws Exception {
        try (EventLogWriter writer = new MyWriter(...)) {
            writer.writeEventLogDataAsync(events).get();
            // assert events persisted
        }
    }
}
```

Для IT-сценариев используйте `onec-log-testkit` (см. `TestDataGenerator`, `AbstractClickHouseE2ETest` и аналоги).

---

## См. также

- [ARCHITECTURE.md](ARCHITECTURE.md) — общая архитектура producer-consumer
- [CONFIGURATION.md](CONFIGURATION.md) — параметры конфигурации
- [CLI.md](CLI.md) — native CLI
