# Архитектура проекта

## Обзор

`1cexporter` реализует паттерн "Производитель-Потребитель" (Producer-Consumer) для эффективной обработки потока событий. Это позволяет отделить процесс чтения и парсинга файлов (который может быть ограничен I/O диска) от процесса отправки данных в хранилище (ограниченного сетью или производительностью БД).

### Поток данных

```mermaid
graph LR
    subgraph Source [Источник данных]
        LGP[Файлы .lgp]
        LGF[Файл .lgf]
    end

    subgraph Parser [Модуль onec-log-parser]
        Reader[LgpReader]
        LGFReader[LgfReader]
    end

    subgraph Core [Ядро обработки]
        Exporter[EventLogExporter]
        Queue[BlockingQueue<br/>(Буфер)]
    end

    subgraph Spill [Disk Spill Buffer]
        FW[FallbackEventLogWriter]
        DSW[DiskSpillWriter]
        SRS[SpillReplayService]
    end

    subgraph Writers [Модуль onec-log-exporter]
        Pool[Пул потоков записи]
        CH[ClickHouseStorage]
        ES[ElasticSearchStorage]
        OS[OpenSearchStorage]
        LS[LogstashStorage]
        LK[LokiStorage]
        AL[AlloyStorage]
        VL[VictoriaLogsStorage]
        FS[FileStorage]
    end

    subgraph Metrics [Мониторинг]
        EM[ExportMetrics]
        Prom[Prometheus]
    end

    subgraph Destination [Хранилище]
        DB[(ClickHouse /<br/>Elasticsearch /<br/>OpenSearch /<br/>Logstash /<br/>Loki / Alloy /<br/>VictoriaLogs / File)]
    end

    LGP --> Reader
    LGF --> LGFReader
    LGFReader -.-> Reader
    Reader --> Exporter
    Exporter -- EventLogItem --> Queue
    Queue --> Pool
    Pool --> FW
    FW -->|decorator| CH
    FW -->|decorator| ES
    FW -->|decorator| OS
    FW -->|decorator| LS
    FW -->|decorator| LK
    FW -->|decorator| AL
    FW -->|decorator| VL
    FW -->|decorator| FS
    FW -.->|fallback| DSW
    SRS -.->|replay| FW
    CH --> DB
    ES --> DB
    OS --> DB
    LS --> DB
    LK --> DB
    AL --> DB
    VL --> DB
    FS --> DB
    CH -.-> EM
    ES -.-> EM
    OS -.-> EM
    LS -.-> EM
    LK -.-> EM
    AL -.-> EM
    VL -.-> EM
    FS -.-> EM
    EM -.-> Prom
```

> **Примечание:** `FallbackEventLogWriter` (FW) — это decorator, оборачивающий один конкретный `EventLogWriter` (например, `LokiStorage`). На диаграмме он показан с линиями ко всем бэкендам для наглядности, но в реальности каждый экспортер имеет свой экземпляр FW, привязанный к одному целевому хранилищу.

## Основные компоненты

### 1. Reader (Парсер)

Находится в модуле `onec-log-parser`.

* **LgpReader:** Читает текстовый формат журналов 1С (.lgp). Поддерживает отслеживание позиции (tailing) для инкрементального чтения.
* **LgfReader:** Читает файл словаря (`1Cv8.lgf`), который содержит маппинг идентификаторов (UUID) в человекочитаемые строки (имена пользователей, типы событий, метаданные).

### 2. Exporter (Оркестратор)

Находится в модуле `onec-log-exporter`.
Класс `EventLogExporter` управляет жизненным циклом процесса:

* Инициализирует чтение с сохраненной позиции.
* Читает события в главном потоке. `Error` из чтения — в том числе конвертера при разрешении ссылок
  (ADR-0016) — выходит из `start()` как есть, после обычного закрытия конвейера, и менеджер записывает
  отказ сессии; событие, на котором он случился, остаётся перед курсором. Так же, но обёрнутым в
  `EventLogExporterException`, выходит исключение из чтения, в том числе сбой разрешения ссылок —
  `ReferenceResolutionException` (ADR-0017). Отмена посреди разрешения ссылок события не даёт: читатель
  возвращает `null`, событие перечитает следующая сессия (#148).
* Помещает события в блокирующую очередь (`ArrayBlockingQueue`).
* Управляет пулом потоков-писателей (`WriterTask`).
* Обрабатывает корректное завершение (Graceful Shutdown).
* Отказывает сессией, если запись сломалась: поток-писатель вышел из цикла не по остановке — на `Error`
  или сбое мимо слоя повторов. Чтение останавливается, конвейер закрывается обычным путём, `start()`
  бросает `EventLogExporterException`, и менеджер повторяет попытку после паузы (ADR-0013). Без этого
  сессия жила бы без писателей, держа слот `max-concurrent-exporters`.

### 3. Writer (Писатель)

Реализации интерфейса `EventLogWriter` в `onec-log-exporter`.

* Асинхронно получает пакеты (батчи) событий из очереди.
* Формирует запросы к целевой системе (например, `INSERT` в ClickHouse или `Bulk API` в Elasticsearch).
* Сохраняет позицию чтения (`EventLogPosition`) после успешной записи пакета. Это обеспечивает гарантию доставки "at least once".

#### ClickHouseStorage

* Использует JDBC-драйвер ClickHouse.
* Автоматически создаёт схему таблиц (`EventLogItems`, `EventLogCursors`).
* Поддерживает batch-вставки для высокой производительности.
* **Изоляция нескольких экспортёров (2.5).** Колонка `StorageQualifier` есть и в `EventLogItems`, и в
  `EventLogCursors`; курсорная таблица — `ReplacingMergeTree(Id)` с `ORDER BY (LockChar, StorageQualifier)`,
  чтение фильтрует по `StorageQualifier`. Так несколько экспортёров (в т.ч. несколько ИБ с одинаковым
  `databaseName`) держат отдельные строки курсора и атрибутируемые данные в одной физической БД.
* **Апгрейд 2.4→2.5 (осознанное ограничение).** В отличие от OpenSearch/Elasticsearch (где чтение курсора
  имеет fallback на legacy-`_id` `current_position`) и файловых бэкендов (где legacy cursor-файл копируется
  в qualifier-имя), ClickHouse **не** содержит legacy-fallback: чтение курсора с непустым `StorageQualifier`
  не найдёт 2.4-строку (где квалификатор пуст) и приведёт к перечитыванию журнала с начала. Это допустимо,
  т.к. изоляция CH выпускалась на пустом проде (таблиц 2.4 нет). Если когда-либо потребуется непрерывность
  апгрейда для существующей 2.4-инсталляции ClickHouse — нужна отдельная правка кода (fallback-чтение строки
  курсора с `StorageQualifier = ''`, симметрично OpenSearch/Elasticsearch).

#### ElasticSearchStorage

* Использует официальный Elasticsearch Java API Client.
* Поддерживает кластерную конфигурацию с несколькими узлами.
* Поддерживает Basic Auth и API Key аутентификацию.
* Настраиваемая ротация индексов (по часам, дням).
* **Монотонный курсор (2.9).** Документ курсора пишется с `version_type=external` и `version` = id
  позиции, поэтому кластер сам отвергает (409) запись, которая откатила бы курсор назад. Это нужно
  потому, что `CursorWatermarkPersister` бросает попытку по `saveTimeout`, **не отменяя** уже
  отправленный запрос: медленный `save(30)` может примениться после `save(40)`. Отвергнутая запись —
  не ошибка (в хранилище уже более новая позиция), future завершается успешно. Локальный guard,
  как в `LogstashCursorStorage`, здесь бы не помог — переупорядочивание происходит внутри бэкенда.

#### OpenSearchStorage

* Использует официальный OpenSearch Java Client.
* Поддерживает кластерную конфигурацию с несколькими узлами.
* Поддерживает Basic Auth и API Key аутентификацию.
* Настраиваемая ротация индексов (по часам, дням, месяцам).
* Опциональное отключение проверки SSL-сертификатов.
* **Монотонный курсор (2.9)** — как в ElasticSearchStorage выше (`version_type=external`).

#### LogstashStorage

* **TCP Input plugin** (с 2.5; ранее — HTTP Input). Постоянные TCP-соединения, протокол JSON Lines,
  режим fire-and-forget (без ACK со стороны Logstash). Порт узла по умолчанию — `5044`.
* Адрес узла задаётся как `host:port`, а не URL; поддерживается IPv6 в скобках (`[::1]:5044`).
* Round-robin выбор узла, переподключение при разрыве, виртуальные потоки для I/O.
* Имя индекса передаётся в поле `@metadata.index`; настраиваемая ротация (по часам, дням, месяцам).
* SSL/TLS с поддержкой собственных truststore. Аутентификация не поддерживается —
  TCP input в Logstash её не предоставляет (в отличие от прежнего HTTP input).
* CircuitBreaker + exponential backoff retry.
* Файловый курсор (`LogstashCursorStorage`) для crash recovery.
* **Окно тихой потери при half-open TCP.** Успешная запись здесь — не доставка: `write` + `flush`
  завершаются, как только байты попали в буфер сокета ядра. Если удалённая сторона закрыла
  соединение незаметно для локальной, первая запись после закрытия обычно всё равно проходит, а
  `RST` приходит только на следующей — батч считается `WRITTEN`, курсор уходит вперёд, переотправки
  не будет. Закрыть окно на этом уровне нельзя: у TCP input нет подтверждения. `socketTimeout`
  не помогает (ограничивает блокирующие **чтения**, а storage из сокета не читает), `SO_KEEPALIVE`
  включён, но дефолтная пауза ОС — порядка двух часов. Кому такое неприемлемо — нужен бэкенд
  с подтверждением.

#### LokiStorage

* Использует Java HttpClient для отправки данных в Grafana Loki Push API (`/loki/api/v1/push`).
* JSON payloads со Snappy или GZIP сжатием.
* Multi-tenancy через заголовок `X-Scope-OrgID`.
* Поддерживает NONE, BASIC и BEARER аутентификацию.
* CircuitBreaker + exponential backoff retry с поддержкой 429 rate limiting.
* Файловый курсор (`LogstashCursorStorage`) для crash recovery.
* Health check endpoint: `/ready`.

#### AlloyStorage

* Использует Java HttpClient для отправки данных в Grafana Alloy OTLP HTTP endpoint (`/v1/logs`).
* Protobuf payloads (OpenTelemetry Protocol) с GZIP сжатием.
* Custom OTLP resource attributes (`Map<String, String>`).
* Поддерживает NONE, BASIC и BEARER аутентификацию.
* CircuitBreaker + exponential backoff retry.
* Файловый курсор (`LogstashCursorStorage`) для crash recovery.
* Health check endpoint: `/v1/logs` (GET); HTTP 405 от OTLP receiver трактуется как «healthy», поскольку подтверждает, что endpoint запущен.
* Зависимость: `io.opentelemetry.proto:opentelemetry-proto`.

#### VictoriaLogsStorage

* Использует Java HttpClient для отправки данных в VictoriaLogs (`/insert/jsonline`).
* JSON Lines (NDJSON) payloads с GZIP сжатием.
* Multi-tenancy через заголовки `AccountID`/`ProjectID`.
* Поддерживает NONE, BASIC и BEARER аутентификацию.
* Field mapping через query params: `_msg_field`, `_time_field`, `_stream_fields`.
* CircuitBreaker + exponential backoff retry.
* Файловый курсор (`LogstashCursorStorage`) для crash recovery.
* Health check endpoint: `/health`.

#### FileStorage

* Запись в локальные файлы (JSON Lines, CSV, LOG формат).
* Поддержка ротации файлов по размеру.
* Файловый курсор для crash recovery.
* Используется для отладки и офлайн-экспорта.

#### FallbackEventLogWriter (Disk Spill Buffer)

* Decorator над `EventLogWriter`, обеспечивающий graceful degradation.
* При любом `Exception`, с которым хранилище не приняло запись, перенаправляет батч в `DiskSpillWriter`; `Error` не спиллится (ADR-0007): на нём отказывает сессия, а батч перечитывает следующая (ADR-0013).
* Потерь не считает: батч, который не взяли ни хранилище, ни буфер, отдаёт экспортёру терминальным отказом записи, и учитывает его экспортёр (ADR-0012).
* `DiskSpillWriter`: WAL-like буфер, один JSON Lines файл на батч, атомарная запись (temp file + `fsync` + rename).
* `SpillReplayService`: фоновый сервис, переотправляющий сохранённые данные при восстановлении storage.
* Настраиваемый максимальный размер буфера и интервал replay.
* `close()` закрывает `replayService` → `primaryWriter` → **дренаж записей в полёте** → `spillWriter`: буфер взводится последним, чтобы брошенный на дедлайне батч успел лечь на диск. Дренаж ограничен `close-drain-timeout-ms` и остатком общего бюджета остановки (`docs/design/spill-rpo.md`).

#### RPO-safe spill и gap-free курсор (с 2.5)

Курсор продвигается через **gap-free watermark** (`CursorWatermarkTracker`): батчам при извлечении из очереди присваивается монотонный `dispatchSeq`, и durable-курсор движется только по непрерывному подтверждённому префиксу — даже когда writer-потоки завершаются вне порядка. Это исключает откат (дубли) и опережение (тихая потеря) при конкурентной записи.

Исход каждого батча различается как `WriteOutcome { WRITTEN, SPILLED, LOST, ABANDONED }`:

* **`WRITTEN`** — подтверждён хранилищем → watermark продвигается.
* **`SPILLED`** — батч на нереплицированном spill-диске, ещё не в хранилище → seq **не подтверждается**; `SpillWatermarkCoordinator` держит курсор, пока `SpillReplayService` не проиграет файл (тогда `onReplayed` → подтверждение → продвижение) или не отправит безнадёжный батч в карантин (`onQuarantined`: курсор отпускается, файл остаётся на диске до `ttl-hours` — ADR-0008). Регистрация двухфазная (с 2.9): путь заявляет `DiskSpillWriter` через `SpillCommitListener` **до** появления файла в каталоге, sequence привязывает экспортёр в `finishBatch`. Поэтому replay, обогнавший привязку, подтверждает seq сразу и потерю не учитывает; эвикция ещё не привязанного файла учитывается отложенно — в момент привязки. Это даёт **RPO=0** для бэкендов, которые подтверждают запись: durable-курсор никогда не опережает данные, принятые хранилищем. **Оговорка для Logstash:** у TCP input подтверждения нет вовсе, поэтому там курсор трейлит «байты отданы ядру», а не «бэкенд принял» — см. раздел `LogstashStorage` выше.
* **`LOST`** — батч, который не взяли ни хранилище, ни спилл (spill упал/переполнен либо CB OPEN без spill) → seq **подтверждается** вместе с событиями батча как потерянными (данных нет, иначе курсор замёрз бы навсегда). В метрику `lost` они идут, когда курсор уходит за батч — открытый персистер принимает водяной знак на нём или дальше; до чего курсор к концу сессии не дошёл, то `discarded` с `reason="cursor_held"`: следующая сессия это перечитает (с 2.9, ADR-0012). Eviction непроигранного spill-файла обрабатывается так же (`reconcileEvicted`).
* **`ABANDONED`** — запись не уложилась в бюджет forced-shutdown (или ожидание прервано), либо бросила мимо слоя повторов (`Error`, сбой вне повторов) и сессия на этом кончается (ADR-0013) → seq **не подтверждается**, со spill-декоратором и без: судьба батча неизвестна, курсор останавливается перед ним, события перечитываются на рестарте. Экспортёр учитывает батч один раз, в момент броска, — `discarded` с `reason="in_flight"`, без сохраняемого курсора `lost`; чем кончится запись потом (декоратор дожидается её в своём `close()`, см. дренаж выше), не учитывается.

Следствие (blast radius): один spilled-батч замораживает курсор для всех последующих до replay — корректно для RPO=0, но при рестарте до replay перечитываются и успешные «хвостовые» батчи (дубли гасятся `deterministicIds`/qualifier-`_id` для OS/ES, at-least-once для CH/HTTP). Для `File` spill отключён (общий диск — единая точка отказа). Подробности — `docs/design/spill-rpo.md`.

#### Изоляция экспортёров (`storageQualifier`)

Несколько экспортёров (в т.ч. несколько ИБ с совпадающим `databaseName`) могут писать в одно хранилище без коллизий курсора/данных. `ExporterKey` вычисляет стабильный `storageQualifier = sha256(path | storageId)[:16]`, который пробрасывается во все бэкенды (cursorId/`_id` для OS/ES, колонка `StorageQualifier` для ClickHouse, labels/attrs/stream-fields для Loki/Alloy/VictoriaLogs, имя файла для File, опционально index для Logstash), в имя cursor-файла и — **с 2.9** — в каталог spill-буфера (`<base>/<destination>/<db>-<qualifier>`, см. `docs/design/spill-rpo.md`). Изоляцию буфера даёт только трёхаргументный `StorageFactory.createStorage`; вызовы без квалификатора делят один каталог `<db>-_none`. С 2.9 квалификатор доезжает и до метрик: `ExportContext.storageQualifier()` → `ExportMetrics`, где per-exporter метры ключуются `(destination, exporter, qualifier)`, поэтому однофамильцы не делят серии и снятие одного не уносит метры соседа. Наборы тегов при этом не изменились — их читают правила `dev/prometheus/` и пиннит `ExportMetricsPrometheusContractTest`; там, где тег-сет однофамильцев не различает (`{exporter}` у `queue.blocked`/`export.batch.size`/queue-gauge), серия общая и снимается только с уходом последнего владельца. Детали по ClickHouse и ограничения апгрейда — выше в разделе ClickHouseStorage; операционные процедуры — `docs/CONFIGURATION.md` и `docs/RUNBOOKS.md`.

### 4. Metrics (Метрики)

Класс `ExportMetrics` интегрируется с Micrometer для экспорта метрик:

* `onec.log.events.exported` — счётчик экспортированных событий с тегом `destination`.
* `onec.log.export.duration` — таймер длительности экспорта пакета.
* `onec.log.events.read` — счётчик прочитанных и конвертированных событий с тегом `source`.
* `onec.log.read.duration` — таймер длительности чтения.
* `onec.log.events.lost` — счётчик безвозвратно потерянных событий: растёт, когда курсор уходит за батч, который не взяли ни хранилище, ни spill (ADR-0012). Инкрементирует только `EventLogExporter`: ни хранилища (при включённом spill любое их исключение уводит батч в буфер — ADR-0007), ни spill-декоратор исход не учитывают. Инвариант закреплён тестом `LostAccountingOwnershipTest`.
* `onec.log.events.discarded` — счётчик недоставленных событий, за которые курсор к концу сессии не ушёл, теги `destination`/`exporter`/`reason` (`shutdown`, `queue_full_on_cancel`, `in_flight`, `cursor_held`). При живом курсоре они перечитываются после рестарта, поэтому отделены от `lost`.
* `onec.log.events.rejected` — счётчик отклонённых записей: событий, которые бэкенд принял в составе запроса, но сохранить не стал (OTLP `partial_success`), тег `destination`. Отделён от `lost` не потому, что потери нет, а потому, что владелец учёта другой: хранилище видит, что часть записей не сохранена, но не может их назвать, поэтому батч не проваливается. Читать вместе с `events.lost`.
* `onec.log.events.bulk.unattributed` — счётчик событий в bulk-ответе, объявившем ошибки без атрибуции по документам, тег `destination`. Батч в этом случае уходит в spill/replay; счёт ведётся по первому ответу, иначе ретраи давали бы кратный учёт.
* `onec.log.events.index.fallback` — счётчик событий, отправленных в `<index>-unknown` из-за нечитаемой отметки времени, тег `destination`. Деградация маршрутизации, не потеря. Отброшенные `null`-элементы сюда не попадают — они только логируются, чтобы безвозвратный drop не прятался в метрике с именем «fallback».
* `onec.log.delivery.lag` / `onec.log.ingest.lag` — таймеры лага доставки (событие→запись) и чтения (событие→чтение), тег `destination`.
* `onec.log.parser.errors` — счётчик ошибок парсинга `.lgp`/`.lgf`, теги `file`/`reason`.
* `onec.log.queue.size` / `onec.log.queue.capacity` / `onec.log.queue.blocked` — наполнение и backpressure внутренней очереди, тег `exporter`.
* `onec.log.query.executed` — счётчик выполненных запросов.
* `onec.log.query.duration` — таймер длительности запросов.
* `onec.log.query.errors` — счётчик ошибок запросов.
* `onec.log.cursor.failures` — счётчик неудачных **попыток** сохранения курсора (каждый ретрай считается отдельно; отвергнутая по монотонности запись ES/OpenSearch — нет, это не сбой; гибель персистера — `Error` сохранения, прерывание его потока — тоже нет: она роняет сессию, ADR-0015, #138). Серия пре-сеедится, поэтому `0` и «метрики нет» различимы.
* `onec.log.events.spilled` — счётчик событий, сохранённых на диск.
* `onec.log.events.spill.replayed` — счётчик событий, переотправленных с диска.
* `onec.log.events.spill.dropped` — счётчик событий, которые буфер не принял при переполнении; в `onec.log.events.lost` они попадают, когда курсор уходит за их батч (ADR-0012).
* `onec.log.events.spilled.exported` — счётчик событий, подтверждённых хранилищем после replay.
* `onec.log.spill.pending.files` / `onec.log.spill.pending.bytes` — gauge наполнения spill-буфера одного экспортёра; теги `destination`, `exporter`, `qualifier` (см. инвариант о join'ах в `docs/CONFIGURATION.md`). Серия снимается при остановке или самозавершении экспортёра по паре `(exporter, qualifier)` — до 2.9 висела до перезапуска процесса с замороженным значением.
* `onec.log.spill.buffer.full` / `onec.log.spill.evicted.files` / `onec.log.spill.replay.duration` — отказы записи, эвикция и длительность replay.
* `onec.log.spill.replay.failures` / `onec.log.events.spill.quarantined` — неудачные replay файлов буфера (засчитанные к карантину и нет) и события батчей, чей переезд в карантин отпустил курсор; теги `destination`, `exporter`, `qualifier`, серии регистрируются вместе с буфером (ADR-0008).
* `onec.log.spill.quarantine.files` / `onec.log.spill.quarantine.bytes` — gauge файлов и байтов в карантине буфера; в бюджет `max-size-mb` не входят.
* `onec.log.spill.oldest.held.age` — gauge возраста самого старого батча, держащего курсор; `0`, если такого нет. На нём стоит алерт `OnecLogSpillReplayFailure`.
* `onec.log.cursor.pending.batches` — gauge подтверждённых батчей, ждущих более раннего неподтверждённого; растёт, пока батч в спилле держит курсор, и ограничен карантином.
* `onec.log.export.batch.size` — distribution summary фактических размеров батчей, тег `exporter`.
* `onec.log.metrics.tracked.exporters` — gauge числа отслеживаемых имён экспортёров (контроль кардинальности).
* `onec.log.circuit.breaker.*` — gauge состояния, счётчики вызовов по исходу (`success`/`failure`/`rejected`), неудач и переходов CircuitBreaker. Метры circuit breaker хранилища ведёт сессия экспортёра под тегами `destination`, `exporter`, `qualifier` (плюс `name`): хранилище строит circuit breaker без реестра, а `EventLogExporter` привязывает его к метрам экспортёра в `ExportMetrics` (ADR-0011). Между сессиями gauge — `NaN`, счётчики живут до остановки экспортёра. У circuit breaker сервисов запросов только тег `name`.

Кроме `ExportMetrics` инструментированы и другие модули:

* **Парсер** (`MicrometerParserMetrics` в starter, SPI `ParserMetrics`): `onec.log.parser.events.parsed` / `.skipped`, `onec.log.parser.parse.duration`, `onec.log.parser.errors`, `onec.log.parser.data.dropped` (символы, отброшенные из-за превышения `maxPendingDataSize` — потеря данных, в `.lgp` или в `.lgf`), `onec.log.parser.references.missing` (ссылки, которых нет в `.lgf`: событие записано с пустым значением, #152, алерт `OnecLogParserReferencesMissing`), `onec.log.parser.cache.*` (hit rate / size / evictions кэша `.lgf`), `onec.log.reader.lock.wait`, `onec.log.reader.rotation.forced` (принудительная ротация `.lgp`, алерт `OnecLogReaderRotationForced`).
* **Конвертер** (`MicrometerConverterMetrics`, SPI `ConverterMetrics`): `onec.log.converter.duration`, `onec.log.converter.reference.timeout`, `onec.log.converter.failures` и `onec.log.converter.poison.skipped` (события, которые конвертер пропустил, — потеря данных; алерты `OnecLogConverterFailures` и `OnecLogConverterPoisonSkipped`). На `Error` и сбое разрешения ссылок конвертер событие не пропускает: сессия отказывает, событие перечитывается (ADR-0016, ADR-0017).
* **Менеджер** (`ManagerMetrics`): `onec.log.manager.exporters.started` / `.stopped` / `.errors` / `.active` / `.failing` (число экспортёров в отказе, без тегов), `onec.log.manager.watchers.read.failed` (наблюдатели кластера со сбоем чтения `1CV8Clst.lst`, алерт `OnecLogClusterReadFailed`), `onec.log.manager.config.reloads`, а также `onec.log.exporter.admission.waiting` (число путей ИБ, ждущих слота допуска `max-concurrent-exporters`; имя вне префикса `onec.log.manager.*`, #104).
* **Сервер** (`RateLimitFilter`): `onec.log.ratelimit.rejected`, `onec.log.ratelimit.cache.size`;
  (`LoginAttemptService`): `onec.log.auth.failures`, `onec.log.auth.lockouts`.

Метрики доступны через Spring Boot Actuator endpoint `/actuator/prometheus` — он требует
аутентификации с ролью ADMIN, см. [SECURITY.md](SECURITY.md#эндпоинты-actuator).
Полный справочник с Prometheus-именами и тегами — в [CONFIGURATION.md](CONFIGURATION.md#доступные-метрики).

### 5. Tracing (Трассировка)

`EventLogExporter` инструментирован Micrometer Observation API: спан `onec.log.export.session` на сессию
экспорта и дочерний `onec.log.export.write` на каждый батч. Родитель у write-спана задаётся явно, поэтому
trace-контекст переживает передачу батча из producer-потока в виртуальный writer-поток (thread-local
propagation не используется). При no-op `ObservationRegistry` инструментация уходит в fast path.

## Модульная структура

Проект организован как многомодульный Maven-проект:

| Модуль | Описание |
| :--- | :--- |
| **onec-log-core** | Базовые интерфейсы (`EventLogReader`, `EventLogWriter`), модели данных (`EventLogItem`, `EventLogPosition`) и исключения. Не имеет внешних зависимостей от реализации. |
| **onec-log-parser** | Логика разбора файлов форматов 1С. Реализует интерфейс `EventLogReader`. Содержит `LgpReader`, `LgfReader`, `BracketsParser`. |
| **onec-log-converter** | Конвертация AST (`BracketsNode`) в доменные объекты (`EventLogItem`). |
| **onec-log-exporter** | Основная бизнес-логика экспорта. Содержит `EventLogExporter`, реализации `EventLogWriter` для ClickHouse, Elasticsearch, OpenSearch, Logstash, Loki, Alloy, VictoriaLogs и File, disk spill buffer (`FallbackEventLogWriter`), `ConnectionManager`, абстрактные базы `AbstractHttpStorage`/`AbstractBulkStorage`, а также `ExportMetrics`. |
| **onec-log-manager** | Логика управления директориями кластера (`ClstWatcher`) и конфигурацией (`ExportersManager`). Одно наблюдение за папками на процесс (`FolderWatchHub`): каталоги кластеров и папки журналов баз идут через один `WatchService` (ADR-0019). |
| **onec-log-cli** | Консольное приложение для разового экспорта. Использует `picocli`. Поддерживает вывод в stdout (JSON/CSV/LOG) и экспорт в 7 сетевых хранилищ (ClickHouse, Elasticsearch, OpenSearch, Logstash, Loki, Alloy, VictoriaLogs). Хранилище `File` в CLI не поддерживается — его роль выполняет вывод в stdout с перенаправлением. Конфигурация через CLI-аргументы, переменные окружения (`ONEC_LOG_*`) и файл `onec-log-cli.json`. |
| **onec-log-server** | Веб-сервер (Spring MVC), предоставляющий API и UI для управления. UI: Thymeleaf + Layout Dialect, Adaptive Multi-Density CSS дизайн-система (density toggle + theme toggle). |
| **onec-log-spring-boot-starter** | Автоконфигурация Spring Boot. Связывает все компоненты воедино через `application.properties`. |
| **onec-log-testkit** | Тестовые утилиты и образцы логов для интеграционного тестирования. |

## Диаграмма зависимостей модулей

```mermaid
graph TD
    subgraph "Application Layer"
        Server[onec-log-server]
        CLI[onec-log-cli]
    end

    subgraph "Orchestration Layer"
        Manager[onec-log-manager]
        Starter[onec-log-spring-boot-starter]
    end

    subgraph "Logic Layer"
        Exporter[onec-log-exporter]
        Parser[onec-log-parser]
        Converter[onec-log-converter]
    end

    subgraph "Foundation"
        Core[onec-log-core]
        TestKit[onec-log-testkit]
    end

    Parser --> Core
    Parser --> Converter
    
    Converter --> Core
    
    Exporter --> Core
    Exporter --> Converter
    
    Manager --> Exporter
    Manager --> Parser
    Manager --> Core
    
    Starter --> Exporter
    Starter --> Manager
    
    Server --> Starter
    CLI --> Parser
    CLI --> Converter
    CLI --> Exporter
    
    Parser -.-> TestKit
    Converter -.-> TestKit
    Exporter -.-> TestKit
    Manager -.-> TestKit
    Server -.-> TestKit
```

## Архитектура UI

Модуль `onec-log-server` реализует веб-интерфейс на основе серверного рендеринга:

```mermaid
graph TD
    Templates[Thymeleaf Templates] --> Layout["layout/base.html"]
    Layout --> Pages["dashboard.html, exporters.html, ..."]
    Pages --> Fragments["fragments/sidebar.html, alert.html, ..."]
    CSS[CSS Design System] --> Vars["variables.css"]
    CSS --> Components["components.css"]
    CSS --> PageCSS["pages/*.css"]
    JS[Vanilla JavaScript] --> PageJS["dashboard.js, exporters.js, ..."]
```

* **Шаблонизатор:** Thymeleaf + Thymeleaf Layout Dialect с master-layout `layout/base.html`.
* **Дизайн-система:** Adaptive Multi-Density — два режима плотности (Comfortable/Compact) через `data-density` на `<body>`, переключатель тем Light/Dark через `data-theme`.
* **Стилизация:** CSS Custom Properties — design tokens в `variables.css` (цвета, spacing, density-переменные), компонентные стили (`components.css`, `alerts.css`, `dialogs.css`), page-specific CSS (`pages/*.css`). Primary: `#2563EB`, шрифт: Inter.
* **JavaScript:** Vanilla JS — `theme.js` (ThemeManager: тема + плотность, persistence в localStorage), page-specific JS.
* **Иконки:** Material Symbols Sharp.

## Ключевые особенности реализации

* **Асинхронность:** Чтение и запись развязаны через очередь. Используются Virtual Threads (Java 25) для эффективного I/O.
* **Пакетирование:** Данные пишутся в БД пачками (`portion`) для повышения производительности.
* **Сохранение состояния:** Позиция чтения (файл + смещение) сохраняется в целевой БД. При перезапуске чтение продолжается с прерванного места.
* **Метрики:** Интеграция с Micrometer позволяет мониторить производительность через Prometheus/Grafana.
* **Graceful Shutdown:** Корректное завершение с ожиданием записи оставшихся данных.
