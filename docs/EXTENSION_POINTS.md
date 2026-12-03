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

> **Метрики circuit breaker своего хранилища.** Хранилище, которое реализует `CircuitBreakerOwner`,
> получает метры `onec_log_circuit_breaker_*` под тегами экспортёра даром: их регистрирует сессия
> экспортёра, привязывая circuit breaker хранилища к `ExportMetrics` (#115, ADR-0011). Поэтому
> circuit breaker хранилища строится **без** `meterRegistry` — базовые классы так и делают. Если
> передать реестр, circuit breaker зарегистрирует ещё и свои метры с одним тегом `name`: имя у всех
> хранилищ одного типа общее, и такие серии снова станут общими на всех экспортёров этого типа.
> Имя circuit breaker держите одним и тем же от сессии к сессии: оно входит в метки, и circuit
> breaker новой сессии с другим `name` перерегистрирует метры экспортёра — вызовы прежней сессии,
> которая ещё закрывается, в них уже не попадут.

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

`null` из `readNextEventLogItem` — конец данных или отмена. Если `createReader` с позицией бросает
`LogFileNotFoundException`, экспортёр считает, что файл курсора ротирован, и создаёт ридер заново с
позицией `null` — с начала журнала. С 2.9 (#153) так — только если исключение не называет файла
(`getMissingFile()` — `null`) или называет файл курсора (`position.getFileName()`); иначе исключение
идёт дальше, и сессия отказывает. Называйте недостающий файл конструктором
`LogFileNotFoundException(String, Path)`, если ваш ридер бросает это исключение не только для файла
курсора.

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

Чего нет в источнике, на то тоже отвечают пустым результатом — событие запишется без этой
ссылки. Исключение реализации — сбой разрешения ссылок, а не битое событие: конвертер бросает
`ReferenceResolutionException` с файлом и позицией события, сессия отказывает, и следующая
перечитывает событие (с 2.9, #147, ADR-0017; раньше событие пропускалось). При отмене реализация
может вернуть пустой результат, не дочитав: ответы, полученные после отмены, конвертер не
использует — события из них не собирает, и его перечитывает следующая сессия (#148).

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
    default void recordRotationForced(String lgpFileName) {}
    default void recordDataDropped(String fileName, long droppedChars) {}
    default void recordReferenceMissing(String lgfPath, ObjectType type) {}  // с 2.9, #152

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

Точка расширения — **имя бина** `exportStorageFactory` (ADR-0003). У стартерного бина стоит
`@ConditionalOnMissingBean(name = "exportStorageFactory")`, поэтому ваш занимает его место целиком;
`@Primary` при этом ставить не нужно — стартер помечает бин с этим именем сам (единственное
исключение — ниже):

```java
@Bean("exportStorageFactory")
public StorageFactory exportStorageFactory(...) { ... } // переопределяйте createStorage(...)
```

Имя, а не аннотация, потому что у `@Primary` тогда остаётся один владелец — приложение.

Способ через `@Primary` поддержан наравне и остаётся рабочим:

```java
@Bean
@Primary
public StorageFactory loadBalancingStorageFactory(...) { ... }
```

Он работает при любых включённых бэкендах, ClickHouse включительно. До 2.9 это было не так:
стартерная `clickHouseStorageFactory` сама была помечена `@Primary`, и два `@Primary`-бина одного
типа роняли контекст (`NoUniqueBeanDefinitionException: more than one 'primary' bean found`). Теперь
единственный `@Primary`-бин стартера — экспортная фабрика `exportStorageFactory`, и она уступает
флаг вашей фабрике.

У стартерных фабрик есть `@Order` (ClickHouse 0, Elasticsearch 10, OpenSearch 20, Logstash 30,
Loki 40, Alloy 50, VictoriaLogs 60, File 70): при нескольких включённых бэкендах `exportStorageFactory`
сначала учитывает свойство `onec.log.exporter.preferred-storage` (если указанный бэкенд включён; иначе
пишется WARN и применяется порядок), а без него берёт фабрику с наименьшим `@Order`. Переопределения
через `@Bean("exportStorageFactory")` и `@Bean @Primary StorageFactory` по-прежнему имеют приоритет
выше этого свойства. Ваша фабрика с меньшим `@Order` выигрывает у любого стартерного
бэкенда — **включая ClickHouse**; до 2.9 `@Primary` у ClickHouse был сильнее порядка (см. раздел
апгрейда в [RUNBOOKS.md](RUNBOOKS.md)).

| Ваша фабрика | ClickHouse включён | Что выбирается |
| :--- | :--- | :--- |
| `@Bean("exportStorageFactory")` | да | ваша фабрика |
| `@Primary` | да | ваша фабрика |
| `@Primary` | нет | ваша фабрика |
| `@Order(-100)`, без `@Primary` | да | ваша фабрика |
| `@Order(-100)`, без `@Primary` | нет | ваша фабрика |

Матрица целиком проверяется тестом `StorageFactoryExtensionPointTest` — по строке на кейс.

**Оба способа сразу — единственный случай, когда ваш бин может не выиграть.** Если объявлены и
`@Bean("exportStorageFactory")` без аннотации, и другая `@Bean @Primary StorageFactory`, то отдать
флаг имени нельзя — он столкнулся бы с аннотацией, и контекст упал бы. Выигрывает `@Primary`,
именованный бин остаётся неиспользованным, а стартер пишет об этом WARN:

```
Bean 'exportStorageFactory' is declared by the application but is not used for export:
@Primary StorageFactory [yourPrimaryFactory] outranks it. Keep a single override: drop that
factory, or move its @Primary onto 'exportStorageFactory' — a second @Primary of this type
would fail the context instead.
```

Держите один способ из двух: `@Primary` **переносится** на именованный бин, а не добавляется к нему.

Заменить можно и отдельный бэкенд: у каждой per-backend фабрики стоит
`@ConditionalOnMissingBean(name = "…")`, поэтому `@Bean("clickHouseStorageFactory")` подменяет
именно её, оставляя выбор между бэкендами стартеру.

`exportStorageFactory` возвращает **сам** выбранный бин, а не обёртку над ним, поэтому
`getBean(StorageFactory.class)` отдаёт тот же `*StorageFactoryBean`, что и раньше. Spill-буфер
накладывается **после** выбора фабрики, в `exportersManager`, — фабрика, подменённая любым из
способов, получает его наравне со стартерными.

Если включено больше одного бэкенда, стартер пишет WARN с перечислением бэкендов и именем класса
выбранной фабрики. Механизм выбора в этой строке не называется — его объясняют INFO-строки
`StorageFactoryPrimaryPostProcessor`: одна печатается, когда флаг забирает ваша `@Primary`-фабрика,
другая — когда бин `exportStorageFactory` пришёл от приложения. Нет ни одной — выбор сделан по
`@Order`.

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
