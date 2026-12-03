# База знаний и правила код-ревью

Единый источник правил ревью для локальных сессий и CI (`ci/omp-review.sh`).

## Протокол верификации утверждений

Перед тем как заявить находку о потоке управления, пробросе исключений, состоянии или метриках, подтвердите её по коду:

1. **Поток управления и достижимость.** Проверяйте сигнатуры вызываемых методов: `void`-метод, бросающий исключение на всех ветках, делает последующий `return` недостижимым. В `CompletableFuture.exceptionally` / `handle` / `thenApply` исключение из лямбды завершает future с ошибкой вне зависимости от `return`. Читайте все ветки `if`/`else` и `catch`, не полагаясь на визуальные паттерны.
2. **Проброс исключений снизу вверх.** От точки `throw X` пройдите каждый уровень стека до ближайшего `catch(X)` или суперкласса; если перехват найден, цепочка на нём прерывается. Не утверждайте, что исключение доходит до retry/spill/сессии, не проверив каждый промежуточный метод.
3. **Полный контекст вызывающих мест.** Найдя вызов через поиск, прочитайте **весь** охватывающий метод и убедитесь, что проверили все production-вызовы (отдельно от тестов). Никаких выводов по обрезанному чтению файла — дочитывайте до конца.
4. **Семантика JDK и библиотек.** Перед предложением фикса, завязанного на API (`cancel(true)`, `interrupt()`, `shutdownNow()`, `ConcurrentHashMap`, `hashCode()` и т. п.), сверяйте контракт в Javadoc/исходниках, чтобы фикс реально достигал цели.
5. **Калибровка серьёзности.** P1/P2 — типовой путь отказа (падает один компонент); P3 — одновременный отказ нескольких независимых систем, если домен не требует иного.
6. **Наблюдаемость и метрики.** Перед заявлением о «слепом пятне» прочитайте всю цепочку от источника события до всех `metrics.record*()` (например, `recordSpillBufferFull`, `recordSpillDropped`, `recordLostItems` в сумме могут уже закрывать сценарий).

## Обязательность решений разбора

Решения из `.scratch/<issue>/decisions.md` (и родительских разборов вроде `#165`) обязательны для проекта. Если находка противоречит принятому решению, **не предлагайте правку кода** — выносите её отдельной категорией **«Пересмотреть разбор Qn?»** на решение человека.

## Документы, коммиты, тесты

Классы дефектов, которые ревьюер повторно упускал в истории проекта (`#165`, Q10):

- **Обещания текста шире кода (`#138`, `#140`, `#147`, `#161`)**: javadoc, тело коммита или описание MR утверждают гарантию, которой код не даёт. Сверяйте каждое обещание в документах, javadoc и сообщениях коммитов с фактической реализацией.
- **Утечка ресурса на раннем выходе (`#155`, `#164`)**: при исключении или гонке в конструкторе / инициализации ранее открытые ресурсы (`LgfReader`, `LgpReader`, `ClstWatcher`, клиенты) должны закрываться.
- **Ослабленный или «снятый» тест спеки**: удаление или смягчение проверки может скрыть путь к потере данных; любое ослабление требует доказательства, что инвариант сохранён.
- **Тест на гонку без красной базы**: регрессионный тест обязан быть доказуемо красным на базе (`dev/agent/red-on-base`), а не только зелёным на фиксе.
- **Мутация не того класса дефекта**: мутационная проверка (`dev/agent/mutate.py`) должна ломать именно целевой класс дефекта, а не более простую соседнюю проверку.
- **Смысл у потребителей при смене раскладки/тегов**: изменение формата DTO, ключей, путей или тегов метрик проверяйте по всем потребителям (UI, правила `dev/prometheus/`, контрактные тесты, CLI, документация).

## Антипаттерны — НЕ должны появляться в новом коде

**Virtual Thread Pinning**: Соглашение проекта — `ReentrantLock`, не `synchronized`. Исходная причина (JEP 444) снята в JDK 24+ (JEP 491), проект на Java 25, но `ReentrantLock` даёт `lockInterruptibly()`, позволяя `close()` прервать ожидание подключения (`ConnectionManager.lockForConnect`). Эталон: `ConnectionManager` (double-checked locking через `ReentrantLock` + `AtomicReference`).

**Broad Exception Catching**: `catch (Exception e)` маскирует первопричину и случайно ловит `InterruptedException`/`CancellationException`. Ловите конкретные типы. Допустимо только: (a) верхняя граница ошибки, (b) значимый побочный эффект вроде метрики (Sonar S2139), (c) решение о спилле в `FallbackEventLogWriter` — намеренно для любого `Exception` хранилища (ADR-0007).

**Resource Leak in Parallel Close**: Закрытие ресурсов через `Collections.synchronizedList` теряет suppressed-исключения. Собирайте отказы в потокобезопасную очередь и связывайте через `addSuppressed()`. Эталоны: `EventLogExporter.closeResourcesInParallel()` (`ConcurrentLinkedQueue` + `throwIfExceptions()`), `FallbackEventLogWriter.close()` (`combine()`).

**Missing Idempotency on HTTP POST**: POST-запросы в `AbstractHttpStorage` (Loki, Alloy, VictoriaLogs) не несут request ID — при ретрае после таймаута возможны дубли. Учитывайте это при правках ретраев. `LogstashStorage` работает по TCP JSON Lines без подтверждений.

**Catch-Log-Rethrow (Sonar S2139)**: Логирование и немедленный rethrow дублируют стектрейсы. Либо логируйте, либо пробрасывайте, если в `catch` нет побочного эффекта (метрика, переход состояния, спилл).

**Unnamed Catch Variables (Sonar S7467)**: В Java 22+ используйте `_` для неиспользуемых переменных в `catch (IOException _)`.

**Unnecessary Mockito eq() (Sonar S6068)**: Убирайте `eq()`, когда все аргументы — литералы; оставляйте только при смешивании с матчерами.

## Типичные ошибки из истории проекта

**SSL/TLS Misconfiguration**: Потерянный truststore, неверный формат (JKS vs PKCS12), `sslVerificationEnabled` не доехал до `HttpClient`. Проверяйте прохождение SSL-настроек от properties до фабрики клиента и использование `SslUtils`.

**URL/Path Parsing (Windows)**: Пути Windows в JDBC URL ломаются на экранировании `\`. Используйте URI builder или `Path.toUri()`, следите за двойным `/` при склейке `base + "/" + path`.

**Serialization: LocalDateTime**: Jackson 2 по умолчанию сериализует `LocalDateTime` массивом `[2024,3,15,10,30]`. Клиентские мапперы ES/OS (`ElasticSearchClientFactory`, `OpenSearchClientFactory`) должны вызывать `findAndRegisterModules()` и `disable(WRITE_DATES_AS_TIMESTAMPS)`. Jackson 3 (`tools.jackson`, `ObjectMapperFactory`) пишет ISO-8601 по умолчанию (`DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS`).

**Cursor Flush**: Курсор должен сбрасываться на диск до подтверждения успеха, а сбой `flush()` обязан бросать исключение (`AbstractHttpStorage`, `LogstashStorage`, `LogstashCursorStorage.flush()`, ADR-0015).

**Connection Pool Exhaustion**: JDBC-хранилища обязаны явно задавать лимиты HikariCP (`maxPoolSize`, `connectionTimeout`, `idleTimeout`). Эталон: `ClickHouseClient.createDataSource()`.

**Race in Synchronized Collections**: `Collections.synchronizedList/Map` небезопасны для составных операций и итерации — используйте явную синхронизацию или `CopyOnWriteArrayList`.

**Counter vs Timer Confusion**: Для длительностей используйте `Timer`, для счётчиков — `Counter`. Таймеры проекта не публикуют гистограммы (`_bucket` нет); `onec.log.spill.replay.duration` публикует клиентские перцентили (`dev/prometheus/rules-onec-log.yml`).

**ClickHouse Reserved Words**: `"User"`, `"Connection"` — зарезервированные идентификаторы, всегда берите в двойные кавычки. В `LIKE` экранируйте `%`, `_`, `\`.

**Synthetic Source Shadows the Real One**: Spring Boot ставит обёртку `configurationProperties` в начало `MutablePropertySources`; обход источников без `ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)` никогда не видит реальный источник. Тестируйте с `ConfigurationPropertySources.attach(env)` (у `MockEnvironment` обёртки нет). Тот же класс ошибок — декораторы, скрывающие делегата (`SpillStorageFactoryDecorator`, `ObjectProvider`).

**Test Asserts Through the Container**: `context.getBean(Type.class)` разрешает `@Primary` самостоятельно и проходит, даже если тестируемый бин получил другой коллаборатор. Проверяйте реально внедрённого коллаборатора и доказывайте красную сторону мутацией кода.

## Эталонные паттерны

**Concurrency: ReentrantLock + AtomicReference**: Быстрый путь `AtomicReference.get()`, затем `lock` + перепроверка (`ConnectionManager`).

**Resilience: FallbackEventLogWriter Decorator**: На любое `Exception` основного хранилища пишет батч в `DiskSpillWriter` (ADR-0007); `Error` не спиллится и роняет сессию (ADR-0013); потери учитывает только `EventLogExporter`, не декоратор (ADR-0012).

**Resilience: CircuitBreaker State Machine**: Все сетевые хранилища используют `CircuitBreaker` через `execute`/`executeAsync` (`isCallPermitted`/`recordSuccess`/`recordFailure` — `@Deprecated(forRemoval)`, ADR-0009) и реализуют `CircuitBreakerOwner` (ADR-0011). У `FileStorage` circuit breaker нет.

**Queue: Non-blocking offer() + metrics**: Быстрый путь `ArrayBlockingQueue.offer()`, при переполнении — `recordQueueBlocked` и цикл с таймаутом `offer(item, pollMs, MILLISECONDS)` с проверкой отмены, не `put()`; пауза читателя при простое `pauseIfIdle()` (`EventLogExporter.dispatchReadItem()` / `enqueueBlocking()`).

**Security: Sensitive Data Exclusion & Encryption**: Переопределяйте `toString()` в классах с учётными данными (`UserCredentials`), никогда не логируйте секреты; храните секреты в AES-256-GCM (`FieldEncryptor`, `.storages.key`).

**SQL Safety**: Только `PreparedStatement` с `?` и двойные кавычки для динамических имён таблиц/колонок (`ClickHouseStorage`).

**Error Handling**: Доменные исключения (`StorageException`, `LogParseException`, …) с контекстом и сохранённой причиной; без голых `RuntimeException`.

**HTTP Retry**: `AbstractHttpStorage` (Loki/Alloy/VictoriaLogs) повторяет в собственной async-цепочке, падает сразу на 4xx (кроме 408/429) и учитывает `Retry-After` на 429. `ExponentialBackoffRetry` — уровень экспортёра (`EventLogExporter.WriterTask`), не повторяет `CircuitBreakerOpenException`, `RetryExhaustedException`, `SpilledToBufferException` и сообщённый `Error` (ADR-0013).
