# Руководство по конфигурации

`1cexporter` построен на базе Spring Boot и поддерживает все стандартные способы конфигурации. Настройки можно задавать через файл `application.properties` (или `application.yml`), переменные окружения или аргументы командной строки.

## Миграция с версий ≤ 2.3.0-beta.29 (Elasticsearch / OpenSearch)

В рамках оптимизации bulk-экспорта изменено несколько дефолтов. Это **breaking change** для deployments, неявно полагавшихся на старое поведение.

| Параметр | Старый дефолт | Новый дефолт | Действие для сохранения старого поведения |
| :--- | :--- | :--- | :--- |
| `onec.log.elasticsearch.separation` | `H` (hourly) | `""` (single `-all` index) | Явно задать `H` |
| `onec.log.opensearch.separation` | `H` | `""` | Явно задать `H` |
| `onec.log.logstash.separation` | `H` | `""` | Явно задать `H` |
| `onec.log.elasticsearch.deterministic-ids` | `true` (implicit) | `false` | Явно задать `true` |
| `onec.log.opensearch.deterministic-ids` | `true` (implicit) | `false` | Явно задать `true` |
| `index.refresh_interval` (новые индексы ES/OS) | unset (`1s`) | `30s` | `onec.log.{elasticsearch,opensearch}.refresh-interval=1s` |

Для существующих индексов применить новый `refresh_interval` вручную:

```http
PUT /<index_pattern>/_settings
{ "index.refresh_interval": "30s" }
```

При неявной hourly-ротации архивные нагрузки порождают сотни мелких индексов и shard explosion — это и было первопричиной просадки throughput на старых дефолтах.

## Рефакторинг: nested-классы конфигурации → отдельные файлы

Вложенные конфигурационные классы вынесены из `OnecLogProperties` в пакет `com.onec.log.starter.properties` как самостоятельные классы `OnecLog<Domain>Properties` (`OnecLogClickHouseProperties`, `OnecLogSpillProperties`, `OnecLogMetricsProperties` и т.д.).

- **YAML/properties-ключи без изменений.** Ключи `onec.log.clickhouse.*`, `onec.log.spill.*`, `onec.log.metrics.*` и т.д. остались прежними — существующие `application.yml`/`application.properties` работают как раньше.
- **Environment variables** (`ONEC_LOG_*`) — без изменений.
- `OnecLogProperties` больше не содержит вложенных классов; геттеры (`getClickhouse()`, `getSpill()` и т.д.) возвращают соответствующие `OnecLog<Domain>Properties`.
- Логика разрешения каталога spill доступна как статический метод `OnecLogSpillProperties.resolveBaseDirectory(String)`.

## Миграция на 2.5: изоляция экспортёров и RPO-safe spill

Версия 2.5 вводит две сквозные возможности. **YAML/properties-ключи и Java API обратно-совместимы** — существующие конфигурации продолжают работать без изменений; ниже описано новое поведение и точки внимания при апгрейде. Пошаговые процедуры — в [docs/RUNBOOKS.md](RUNBOOKS.md) (раздел «Апгрейд 2.4 → 2.5» и «Reindex при смене формата `_id`»).

### 1. Изоляция нескольких экспортёров к одному хранилищу (`storageQualifier`)

Если несколько информационных баз пишут в **одно** хранилище с совпадающим `databaseName`, их курсоры и контейнеры данных раньше коллидировали. Теперь каждому экспортёру автоматически назначается стабильный `storageQualifier` = первые 16 hex от `sha256(путь_ИБ | storageId)` (вычисляется из пути ИБ, поэтому уникален даже при `storageId == null`). Квалификатор пробрасывается во все 7 бэкендов:

| Бэкенд | Где применяется различитель |
| :--- | :--- |
| OpenSearch / Elasticsearch | `cursorId = <index>__<qualifier>`; при `deterministic-ids=true` — префикс `_id` документа |
| ClickHouse | колонка `StorageQualifier` в `EventLogItems` и в ключе `EventLogCursors` (`ReplacingMergeTree(Id) ORDER BY (LockChar, StorageQualifier)`) |
| Loki | label `instance=<qualifier>` |
| Alloy (OTLP) | resource-атрибуты `service.instance.id` / `onec.storage.id` |
| VictoriaLogs | поле `instance` + `_stream_fields` |
| File | `storageQualifier` в имени файла |
| Logstash | различитель в `index` — **за флагом** (см. ниже) |

Cursor-файл (Loki/Alloy/VictoriaLogs/File/Logstash) теперь именуется по `storageQualifier`; при апгрейде legacy-файл с именем по `storageId` копируется в новое имя один раз (без перечитывания журнала с нуля).

### 2. RPO-safe spill: курсор не опережает непроигранный буфер

Раньше курсор продвигался сразу после сброса батча в spill (нереплицированная копия на диске узла) → гибель диска до replay означала безвозвратную потерю при уже продвинутом курсоре (RPO > 0). Теперь durable-курсор **не двигается мимо spilled-батча** до его успешного replay: исход записи различается как `WRITTEN` / `SPILLED` / `LOST` (`SpillWatermarkCoordinator`). Следствия:

- **`spill.enabled` по умолчанию включён** для удалённых бэкендов в режиме сервера; для `File` spill **жёстко отключён** (общий диск — единая точка отказа, replay через тот же диск бессмыслен).
- Один spilled-батч **замораживает курсор** для всех последующих (даже успешно записанных) до replay — это корректно для RPO=0, но при рестарте до replay перечитываются и они → возможны дубли (для OS/ES гасятся `deterministic-ids`/qualifier-`_id`; для CH/HTTP — at-least-once). Митигирование: быстрый `replay-interval-seconds` и мониторинг застрявшего курсора.
- Терминально потерянный батч (`LOST`: spill упал/переполнен или CB OPEN без spill) **двигает** курсор — иначе пайплайн встал бы навсегда; потеря видна в метрике `onec_log_events_lost_total`, не в курсоре.

### 3. Связь `deterministic-ids` ↔ формат `_id` (OpenSearch/Elasticsearch)

При `deterministic-ids=true` формат `_id` в 2.5 — `<qualifier>_<fileName>_<endPosition>` (раньше `<fileName>_<endPosition>`). Для **раздельных** индексов на ИБ это прозрачно. Для **общего** индекса старые документы 2.4 не будут дедуплицироваться с новыми (другой `_id`) → на стыке релизов нужен reindex или приём дублей; процедура — в [RUNBOOKS.md](RUNBOOKS.md).

### 4. ClickHouse: апгрейд курсора не поддержан (осознанно)

Чтение курсора ClickHouse фильтрует по `StorageQualifier` без отката на пустое значение, поэтому апгрейд **существующей** 2.4-инсталляции дал бы перечитывание журнала с нуля. Изоляция CH выпускалась на пустом проде (таблиц 2.4 нет), поэтому миграция не реализована. Подробнее — [docs/ARCHITECTURE.md](ARCHITECTURE.md) (раздел ClickHouseStorage).

## Файлы конфигурации

### Расположение файла конфигурации

При установке из пакета файл `application.properties` создаётся автоматически с закомментированными значениями по умолчанию. При обновлении существующий файл конфигурации не перезаписывается.

| Установка | Путь |
| :--- | :--- |
| Linux (DEB/RPM) | `/etc/1cexporter/application.properties` |
| Windows (MSI) | `C:\ProgramData\1cexporter\application.properties` |
| Docker | Монтировать volume: `-v ./application.properties:/app/config/application.properties` |
| JAR | `./config/application.properties` или `./application.properties` рядом с jar |

### Приоритет конфигурации

Приложение ищет конфигурацию в следующих местах (в порядке приоритета):

1. Аргументы командной строки.
2. Внешний файл конфигурации (см. таблицу выше).
3. `application.properties` (или YAML) в текущей директории.
4. `config/application.properties` в текущей директории.
5. Внутренние настройки по умолчанию.

Для Docker-контейнеров рекомендуется монтировать файл конфигурации в `/config/application.properties` или использовать переменные окружения.

## Переменные окружения

Любое свойство можно задать через переменную окружения, используя стандартное правило Spring Boot: точки заменяются на подчеркивания, а имя приводится к верхнему регистру.

Пример: `onec.log.clickhouse.url` -> `ONEC_LOG_CLICKHOUSE_URL`.

## Справочник параметров

Все параметры находятся в пространстве имен `onec.log`.

### Основные настройки

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.enabled` | boolean | `true` | Включает или отключает автоконфигурацию экспортера. |
| `onec.log.portion` | int | `1000` | Размер пакета событий (количество записей), обрабатываемых за одну итерацию записи. |
| `onec.log.writing-max-dop` | int | `1` | Степень параллелизма записи (количество потоков, пишущих в хранилище). |
| `onec.log.collected-factor` | int | `2` | Множитель для размера внутренней очереди. Емкость очереди = `portion` * `collected-factor`. |
| `onec.log.load-archive` | boolean | `false` | Режим загрузки архива. Если `true`, процесс остановится после чтения всех доступных логов (не ждет новых). |
| `onec.log.reading-timeout` | int | `5` | Тайм-аут чтения (в секундах) при ожидании новых событий в режиме Live. |
| `onec.log.time-zone` | String | *пусто* | Временная зона логов (например, `Europe/Moscow`). Если пусто, используется системная. |
| `onec.log.skip-events-before-date` | Date | 1970-01-01 | Пропускать все события до указанной даты. |

### Настройки планировщика виртуальных потоков

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.scheduler-parallelism` | int | *availableProcessors* | Количество carrier threads для планировщика виртуальных потоков (`jdk.virtualThreadScheduler.parallelism`). Определяет сколько виртуальных потоков могут физически выполняться на CPU одновременно. Требует перезапуск. |

> **Примечание:** По умолчанию JVM использует количество доступных процессоров. Уменьшение этого значения ограничивает потребление CPU приложением, но не влияет на количество одновременно активных экспортеров (`max-concurrent-exporters`). Экспортеры преимущественно выполняют I/O-операции, поэтому даже при малом количестве carrier threads они эффективно переключаются.

### Настройки JVM

Приложение поставляется с оптимизированными JVM-параметрами по умолчанию. Способ переопределения зависит от варианта установки.

#### JVM-флаги по умолчанию

| Флаг | Значение | Описание |
| :--- | :--- | :--- |
| `-Xms` / `-Xmx` | `256m` / `512m` | Начальный и максимальный размер heap |
| `-XX:MaxMetaspaceSize` | `192m` | Ограничение metaspace (защита от утечки classloader-ов) |
| `-XX:MaxDirectMemorySize` | `128m` | Ограничение direct memory (NIO-буферы HTTP-клиентов) |
| `-XX:ReservedCodeCacheSize` | `128m` | Размер code cache для JIT-компилятора |
| `-XX:+ExitOnOutOfMemoryError` | — | Завершение JVM при OutOfMemoryError для перезапуска оркестратором |
| `-XX:+HeapDumpOnOutOfMemoryError` | — | Создание heap dump при OOM (только Docker) |
| `-XX:NativeMemoryTracking` | `summary` | Трекинг native memory (`jcmd <pid> VM.native_memory`) (только Docker) |
| `-XX:-OmitStackTraceInFastThrow` | — | Полные stack traces после JIT-оптимизации |

#### Переопределение JVM-параметров

| Установка | Способ переопределения |
| :--- | :--- |
| Docker | Переменные окружения `JAVA_HEAP_OPTS`, `JAVA_OPTS`, `JAVA_EXTRA_OPTS` (см. [DOCKER.md](DOCKER.md#jvm-параметры)) |
| Linux (DEB/RPM) | Файл `/etc/1cexporter/1cexporter.conf`, переменная `JAVA_TOOL_OPTIONS` |
| Windows (MSI) | Реестр: `HKLM\SYSTEM\CurrentControlSet\Services\1CExporter\Parameters`, или переменная окружения `JAVA_TOOL_OPTIONS` |

Пример для Linux (systemd):

```bash
# /etc/1cexporter/1cexporter.conf
JAVA_TOOL_OPTIONS=-Xms512m -Xmx1g -XX:MaxMetaspaceSize=192m -XX:MaxDirectMemorySize=128m -XX:ReservedCodeCacheSize=128m -XX:+ExitOnOutOfMemoryError -XX:-OmitStackTraceInFastThrow
```

### Настройки экспортера

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.exporter.max-concurrent-exporters` | int | `3` | Максимальное количество одновременно работающих экспортеров (диапазон: 1-1000). |
| `onec.log.exporter.idle-pause-ms` | long | `500` | Пауза (мс) при отсутствии новых событий. Влияет на нагрузку CPU в режиме ожидания (минимум: 20). |
| `onec.log.exporter.retry-attempts` | int | `3` | Количество повторных попыток при ошибке записи. |
| `onec.log.exporter.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff между попытками. |
| `onec.log.exporter.restart-delay-sec` | int | `5` | Задержка (сек) перед перезапуском экспортера после ошибки. |

### Настройки завершения работы

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.shutdown.graceful-timeout-sec` | int | `30` | Время ожидания (сек) для завершения записи очереди при штатной остановке. |
| `onec.log.shutdown.force-timeout-sec` | int | `5` | Время ожидания (сек) для принудительного завершения потоков. |

### Настройки конвертера

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.converter.reference-resolution-timeout-sec` | long | `5` | Тайм-аут (сек) для разрешения ссылок на метаданные (пользователи, компьютеры, приложения). |

### Настройки Spill Buffer

Spill Buffer — механизм сохранения событий на диск при недоступности хранилища.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.spill.enabled` | boolean | `true` | Включить disk spill buffer. Применяется ко всем удалённым бэкендам; для `File`-хранилища автоматически пропускается. |
| `onec.log.spill.directory` | String | *temp dir* | Директория для spill-файлов. По умолчанию: `{java.io.tmpdir}/1cexporter-spill`. |
| `onec.log.spill.max-size-mb` | long | `1024` | Максимальный общий размер spill-файлов (MB). При превышении новые события будут потеряны. |
| `onec.log.spill.replay-interval-seconds` | long | `30` | Интервал (сек) между попытками воспроизведения spill-файлов. |
| `onec.log.spill.ttl-hours` | long | `72` | TTL spill-файлов (часы); файлы старше удаляются при очистке. `0` — отключить TTL-очистку. |
| `onec.log.spill.eviction-enabled` | boolean | `true` | Удалять самые старые spill-файлы при превышении `max-size-mb`. |

Развёрнутое описание семантики (RPO, заморозка курсора, метрики, alert rules) — в разделе
[Spill Buffer: семантика, метрики и эксплуатация](#spill-buffer-семантика-метрики-и-эксплуатация).

### Настройки сервера

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `server.port` | int | `8080` | Порт HTTP-сервера. Переменная окружения: `SERVER_PORT`. |
| `onec.log.server.health-check-timeout-sec` | int | `5` | Тайм-аут (сек) для health check операций. |
| `onec.log.server.test-connection-timeout-sec` | int | `10` | Тайм-аут (сек) для тестирования подключения к хранилищу. |
| `onec.log.server.config-file` | String | `config.json` | Путь к файлу конфигурации (JSON, сохраняется из UI). |
| `onec.log.server.storages-file` | String | `storages.json` | Путь к файлу конфигурации хранилищ. |
| `onec.log.server.exporters-file` | String | `exporters.json` | Путь к файлу реестра экспортеров. |
| `onec.log.server.trust-forwarded-headers` | boolean | `false` | Доверять forwarded headers (X-Forwarded-For и др.) от обратного прокси. |
| `onec.log.server.exporter-revival-interval-ms` | long | `60000` | Интервал (мс) между попытками перезапуска (revival) остановленных экспортеров. |

### Настройки Query API

Параметры бэкенда поиска событий, используемого веб-интерфейсом и `GET /api/events`.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.query.preferred-storage` | StorageType | *пусто* | Предпочитаемый бэкенд для Query API: `CLICKHOUSE`, `ELASTICSEARCH`, `OPENSEARCH`. Если не задан — порядок fallback: ClickHouse > Elasticsearch > OpenSearch. |
| `onec.log.query.max-export-records` | int | `1000000` | Максимальное количество записей при экспорте через Query API. |
| `onec.log.query.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker Query API в OPEN. |
| `onec.log.query.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN. |
| `onec.log.query.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |

### Настройки ClickHouse

Настройки для записи в базу данных ClickHouse.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.clickhouse.enabled` | boolean | `false` | Включает экспорт в ClickHouse. |
| `onec.log.clickhouse.url` | String | - | JDBC URL подключения. HTTP: `jdbc:clickhouse://host:8123/db`, HTTPS: `jdbc:ch:https://host:8443/db`. Также поддерживается `jdbc:ch://` (HTTP). |
| `onec.log.clickhouse.username` | String | - | Имя пользователя базы данных. |
| `onec.log.clickhouse.password` | String | - | Пароль пользователя. |
| `onec.log.clickhouse.max-concurrent-writes` | int | `20` | Максимальное количество одновременных операций записи в ClickHouse. Ограничивает нагрузку на БД и предотвращает исчерпание carrier threads. |
| `onec.log.clickhouse.read-retry-attempts` | int | `3` | Количество повторных попыток при ошибке чтения. |
| `onec.log.clickhouse.read-retry-delay-ms` | long | `1000` | Задержка (мс) между повторными попытками чтения. |
| `onec.log.clickhouse.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.clickhouse.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN. |
| `onec.log.clickhouse.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.clickhouse.pool-max-size` | int | `10` | Максимальный размер пула соединений HikariCP. |
| `onec.log.clickhouse.pool-min-idle` | int | `2` | Минимальное количество простаивающих соединений в пуле. |
| `onec.log.clickhouse.pool-connection-timeout-ms` | long | `30000` | Тайм-аут (мс) ожидания соединения из пула. |
| `onec.log.clickhouse.pool-idle-timeout-ms` | long | `600000` | Время (мс) простоя соединения до закрытия. |
| `onec.log.clickhouse.pool-max-lifetime-ms` | long | `1800000` | Максимальное время жизни (мс) соединения в пуле. |
| `onec.log.clickhouse.pool-leak-detection-threshold-ms` | long | `60000` | Порог (мс) для детекции утечки соединений. |

### Настройки Elasticsearch

Настройки для записи в Elasticsearch.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.elasticsearch.enabled` | boolean | `false` | Включает экспорт в Elasticsearch. |
| `onec.log.elasticsearch.url` | String | - | URL узла (для простой конфигурации). |
| `onec.log.elasticsearch.username` | String | - | Имя пользователя (Basic Auth). |
| `onec.log.elasticsearch.password` | String | - | Пароль. |
| `onec.log.elasticsearch.separation` | String | `""` | Периодичность ротации индексов: `H` — по часам, `D` — по дням, `M` — по месяцам, пустая строка — единый индекс с суффиксом `-all` (рекомендовано для архивных логов 1С). `H` для архивных нагрузок вызывает shard explosion. |
| `onec.log.elasticsearch.deterministic-ids` | boolean | `false` | Использовать детерминированный `_id` документа из `(fileName, endPosition)` для exactly-once dedup на retry. По умолчанию `false` — Elasticsearch автогенерирует `_id`, что даёт ~10–20% выше throughput, но может привести к дубликатам только для in-flight retry-батча. Включать только когда строго требуется exactly-once. |
| `onec.log.elasticsearch.refresh-interval` | String | `30s` | `index.refresh_interval` для index template и, как следствие, для **новых** индексов. Формат — единицы времени ES (`30s`, `1m`, `-1` для отключения). Дефолт `30s` батчит refresh-циклы и резко повышает throughput на bulk-нагрузках. Для уже существующих индексов нужно применить вручную: `PUT /<index>/_settings { "index.refresh_interval": "30s" }`. |
| `onec.log.elasticsearch.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.elasticsearch.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.elasticsearch.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.elasticsearch.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.elasticsearch.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.elasticsearch.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.elasticsearch.nodes` | List | - | Список узлов для кластерной конфигурации (см. ниже). |

#### Конфигурация узлов Elasticsearch

При использовании списка узлов (`onec.log.elasticsearch.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | Адрес хоста (например, `es-node-1:9200`). |
| `authenticationType` | String | Тип аутентификации: `NONE`, `BASIC`, `API_KEY`. |
| `userName` | String | Имя пользователя для Basic Auth. |
| `password` | String | Пароль для Basic Auth. |
| `apiKey` | String | API Key (альтернатива логину/паролю). |
| `id` | String | ID для API Key (опционально). |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12). |
| `truststorePassword` | String | Пароль truststore (PKCS12 — по умолчанию пустой, JKS — `changeit`, PEM — игнорируется). |

### Настройки OpenSearch

Настройки для записи в OpenSearch.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.opensearch.enabled` | boolean | `false` | Включает экспорт в OpenSearch. |
| `onec.log.opensearch.url` | String | - | URL узла (для простой конфигурации). |
| `onec.log.opensearch.username` | String | - | Имя пользователя (Basic Auth). |
| `onec.log.opensearch.password` | String | - | Пароль. |
| `onec.log.opensearch.separation` | String | `""` | Периодичность ротации индексов: `H` — по часам, `D` — по дням, `M` — по месяцам, пустая строка — единый индекс с суффиксом `-all` (рекомендовано для архивных логов 1С). `H` для архивных нагрузок вызывает shard explosion. |
| `onec.log.opensearch.deterministic-ids` | boolean | `false` | Использовать детерминированный `_id` документа для exactly-once dedup на retry. По умолчанию `false` — OpenSearch автогенерирует `_id`, что даёт ~10–20% выше throughput, но может привести к дубликатам только для in-flight retry-батча. Включать только когда строго требуется exactly-once. **2.5:** при включении формат `_id` = `<storageQualifier>_<fileName>_<endPosition>` (для изоляции экспортёров в общем индексе); смена формата ломает дедуп со старыми документами 2.4 в shared-index — см. раздел «Миграция на 2.5» и [RUNBOOKS.md](RUNBOOKS.md). |
| `onec.log.opensearch.refresh-interval` | String | `30s` | `index.refresh_interval` для index template и, как следствие, для **новых** индексов. Формат — единицы времени OS (`30s`, `1m`, `-1` для отключения). Дефолт `30s` батчит refresh-циклы и резко повышает throughput на bulk-нагрузках. Для уже существующих индексов нужно применить вручную: `PUT /<index>/_settings { "index.refresh_interval": "30s" }`. |
| `onec.log.opensearch.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.opensearch.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.opensearch.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.opensearch.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.opensearch.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.opensearch.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.opensearch.nodes` | List | - | Список узлов для кластерной конфигурации (см. ниже). |

#### Конфигурация узлов OpenSearch

При использовании списка узлов (`onec.log.opensearch.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | Адрес хоста (например, `https://os-node-1:9200`). |
| `authenticationType` | String | Тип аутентификации: `NONE`, `BASIC`, `API_KEY`. |
| `userName` | String | Имя пользователя для Basic Auth. |
| `password` | String | Пароль для Basic Auth. |
| `apiKey` | String | API Key (альтернатива логину/паролю). |
| `id` | String | ID для API Key (опционально). |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12). |
| `truststorePassword` | String | Пароль truststore (PKCS12 — по умолчанию пустой, JKS — `changeit`, PEM — игнорируется). |

### Настройки Logstash

Настройки для записи в Logstash через **TCP Input plugin** (codec `json_lines`).

> **Изменение с 2.5.** Ранее экспорт шёл через HTTP Input plugin. Сейчас `LogstashStorage`
> держит постоянные TCP-соединения и пишет JSON Lines в режиме fire-and-forget (без ACK).
> Адрес узла задаётся как `host:port` (не URL), порт по умолчанию — `5044`.
> Схема (`tcp://`, `http://`) в значении, если указана, отбрасывается.
> Аутентификация на уровне протокола отсутствует — TCP input в Logstash её не поддерживает.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.logstash.enabled` | boolean | `false` | Включает экспорт в Logstash. |
| `onec.log.logstash.url` | String | - | Адрес Logstash TCP Input в формате `host:port` (например, `localhost:5044`). Если порт опущен — используется `5044`. |
| `onec.log.logstash.separation` | String | `""` | Периодичность ротации индексов: `H` — по часам, `D` — по дням, `M` — по месяцам, пустая строка — единый индекс с суффиксом `-all` (рекомендовано для архивных логов 1С). |
| `onec.log.logstash.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.logstash.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.logstash.batch-timeout-sec` | int | `60` | Тайм-аут (в секундах) для операций пакетной записи. |
| `onec.log.logstash.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |
| `onec.log.logstash.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.logstash.cursor-retry-attempts` | int | `2` | Количество повторных попыток сохранения курсора. |
| `onec.log.logstash.cursor-retry-delay-ms` | long | `500` | Задержка (мс) между попытками сохранения курсора. |
| `onec.log.logstash.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.logstash.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.logstash.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.logstash.nodes` | List | - | Список узлов для кластерной конфигурации (см. ниже). |

> **2.5, изоляция Logstash (за флагом).** Добавление `storageQualifier` в имя `index` для Logstash управляется **JVM-свойством** `-Donec.log.logstash.append-qualifier-to-index=true` (по умолчанию `false`). Флаг выключен, чтобы не ломать downstream ILM/mapping до согласования; изоляция **курсора** Logstash работает всегда (cursor-файл по qualifier).

#### Конфигурация узлов Logstash

При использовании списка узлов (`onec.log.logstash.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | Адрес Logstash TCP Input в формате `host:port` (например, `logstash-node-1:5044`). Порт по умолчанию — `5044`. Поддерживается IPv6 в скобках: `[::1]:5044`. |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). Применяется, когда Logstash TCP input настроен с `ssl_enabled => true`. |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12) для TLS-соединения. |
| `truststorePassword` | String | Пароль truststore. Для PKCS12 по умолчанию пустой, для JKS — `changeit`, для PEM игнорируется. |
| `connectTimeout` | Duration | Тайм-аут установки TCP-соединения (по умолчанию `10s`). |
| `socketTimeout` | Duration | Тайм-аут операций на сокете (по умолчанию `30s`). |

> Поля `authenticationType`, `userName`, `password` унаследованы от общей базы `AbstractStorageNode`,
> но **не применяются** для Logstash: TCP input не поддерживает аутентификацию.
> Для ограничения доступа используйте сетевые средства (firewall, mTLS на стороне Logstash).

### Настройки Loki

Настройки для записи в Grafana Loki через Push API.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.loki.enabled` | boolean | `false` | Включает экспорт в Loki. |
| `onec.log.loki.url` | String | - | URL для Loki Push API (например, `http://localhost:3100`). |
| `onec.log.loki.username` | String | - | Имя пользователя (Basic Auth). |
| `onec.log.loki.password` | String | - | Пароль (Basic Auth). |
| `onec.log.loki.bearer-token` | String | - | Bearer токен (например, Grafana Cloud API key). |
| `onec.log.loki.tenant-id` | String | - | Tenant ID для multi-tenant Loki (отправляется как заголовок `X-Scope-OrgID`). |
| `onec.log.loki.gzip-enabled` | boolean | `true` | Включить GZIP сжатие для запросов. |
| `onec.log.loki.protobuf-enabled` | boolean | `false` | Использовать формат Protobuf + Snappy вместо JSON + GZIP (заметно быстрее). |
| `onec.log.loki.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |
| `onec.log.loki.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.loki.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.loki.batch-timeout-sec` | int | `60` | Тайм-аут (в секундах) для операций пакетной записи. |
| `onec.log.loki.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.loki.cursor-retry-attempts` | int | `2` | Количество повторных попыток сохранения курсора. |
| `onec.log.loki.cursor-retry-delay-ms` | long | `500` | Задержка (мс) между попытками сохранения курсора. |
| `onec.log.loki.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.loki.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.loki.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.loki.nodes` | List | - | Список узлов для кластерной конфигурации. |

#### Конфигурация узлов Loki

При использовании списка узлов (`onec.log.loki.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | URL Loki Push API (например, `http://loki-node-1:3100`). |
| `authenticationType` | String | Тип аутентификации: `NONE`, `BASIC`, `BEARER`. |
| `userName` | String | Имя пользователя для Basic Auth. |
| `password` | String | Пароль для Basic Auth. |
| `bearerToken` | String | Bearer токен. |
| `tenantId` | String | Tenant ID (X-Scope-OrgID). |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12). |
| `truststorePassword` | String | Пароль truststore. |
| `connectTimeout` | Duration | Тайм-аут установки соединения (по умолчанию `10s`). |
| `responseTimeout` | Duration | Тайм-аут ожидания ответа (по умолчанию `30s`). |

#### Пример конфигурации Loki

Минимальная конфигурация:

```yaml
onec:
  log:
    loki:
      enabled: true
      url: http://localhost:3100
      cursor-file-path: /var/lib/1cexporter/cursors
```

Grafana Cloud:

```yaml
onec:
  log:
    loki:
      enabled: true
      url: https://logs-prod-us-central1.grafana.net
      bearer-token: ${GRAFANA_CLOUD_API_KEY}
      tenant-id: "12345"
      gzip-enabled: true
      cursor-file-path: /var/lib/1cexporter/cursors
```

### Настройки Alloy

Настройки для записи в Grafana Alloy через OTLP HTTP.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.alloy.enabled` | boolean | `false` | Включает экспорт в Alloy. |
| `onec.log.alloy.url` | String | - | URL для Alloy OTLP HTTP (например, `http://localhost:4318`). |
| `onec.log.alloy.username` | String | - | Имя пользователя (Basic Auth). |
| `onec.log.alloy.password` | String | - | Пароль (Basic Auth). |
| `onec.log.alloy.bearer-token` | String | - | Bearer токен. |
| `onec.log.alloy.gzip-enabled` | boolean | `true` | Включить GZIP сжатие для запросов. |
| `onec.log.alloy.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |
| `onec.log.alloy.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.alloy.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.alloy.batch-timeout-sec` | int | `60` | Тайм-аут (в секундах) для операций пакетной записи. |
| `onec.log.alloy.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.alloy.cursor-retry-attempts` | int | `2` | Количество повторных попыток сохранения курсора. |
| `onec.log.alloy.cursor-retry-delay-ms` | long | `500` | Задержка (мс) между попытками сохранения курсора. |
| `onec.log.alloy.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.alloy.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.alloy.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.alloy.resource-attributes` | Map | - | Custom OTLP resource attributes (например, `service.name`, `deployment.environment`). |
| `onec.log.alloy.nodes` | List | - | Список узлов для кластерной конфигурации. |

#### Конфигурация узлов Alloy

При использовании списка узлов (`onec.log.alloy.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | URL Alloy OTLP HTTP (например, `http://alloy-node-1:4318`). |
| `authenticationType` | String | Тип аутентификации: `NONE`, `BASIC`, `BEARER`. |
| `userName` | String | Имя пользователя для Basic Auth. |
| `password` | String | Пароль для Basic Auth. |
| `bearerToken` | String | Bearer токен. |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12). |
| `truststorePassword` | String | Пароль truststore. |
| `connectTimeout` | Duration | Тайм-аут установки соединения (по умолчанию `10s`). |
| `responseTimeout` | Duration | Тайм-аут ожидания ответа (по умолчанию `30s`). |

#### Пример конфигурации Alloy

Минимальная конфигурация:

```yaml
onec:
  log:
    alloy:
      enabled: true
      url: http://localhost:4318
      cursor-file-path: /var/lib/1cexporter/cursors
```

С OTLP resource attributes:

```yaml
onec:
  log:
    alloy:
      enabled: true
      url: http://alloy:4318
      gzip-enabled: true
      cursor-file-path: /var/lib/1cexporter/cursors
      resource-attributes:
        service.name: 1cexporter
        service.version: "1.2.0"
        deployment.environment: production
        host.name: ${HOSTNAME}
```

#### Настройка Logstash TCP Input Plugin

На стороне сервера Logstash необходимо настроить TCP Input plugin с кодеком `json_lines`:

```ruby
input {
  tcp {
    port => 5044
    codec => json_lines
    # Опционально: SSL/TLS
    ssl_enabled => true
    ssl_certificate => "/etc/logstash/certs/logstash.crt"
    ssl_key => "/etc/logstash/certs/logstash.key"
  }
}

filter {
  # Парсинг даты события
  date {
    match => ["eventDate", "ISO8601"]
    target => "@timestamp"
  }
}

output {
  elasticsearch {
    hosts => ["elasticsearch:9200"]
    # Имя индекса экспортёр передаёт в поле @metadata.index
    # (учитывает separation и, при включённом флаге, storageQualifier)
    index => "%{[@metadata][index]}"
  }
}
```

> Экспортёр добавляет к каждому событию поле `@metadata.index` с рассчитанным именем индекса.
> Если downstream-пайплайн его не использует, имя индекса нужно задавать в конфигурации Logstash явно.

### Настройки VictoriaLogs

Настройки для записи в VictoriaLogs через HTTP JSON Lines API.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.victorialogs.enabled` | boolean | `false` | Включает экспорт в VictoriaLogs. |
| `onec.log.victorialogs.url` | String | - | URL для VictoriaLogs (например, `http://localhost:9428`). |
| `onec.log.victorialogs.username` | String | - | Имя пользователя (Basic Auth). |
| `onec.log.victorialogs.password` | String | - | Пароль (Basic Auth). |
| `onec.log.victorialogs.bearer-token` | String | - | Bearer токен. |
| `onec.log.victorialogs.account-id` | String | - | Account ID для multi-tenancy (заголовок `AccountID`). |
| `onec.log.victorialogs.project-id` | String | - | Project ID для multi-tenancy (заголовок `ProjectID`). |
| `onec.log.victorialogs.gzip-enabled` | boolean | `true` | Включить GZIP сжатие для запросов. |
| `onec.log.victorialogs.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |
| `onec.log.victorialogs.maximum-retries` | int | `3` | Максимальное количество повторных попыток при ошибке. |
| `onec.log.victorialogs.max-retry-timeout-sec` | int | `30` | Максимальный тайм-аут (в секундах) для повторных попыток. |
| `onec.log.victorialogs.batch-timeout-sec` | int | `60` | Тайм-аут (в секундах) для операций пакетной записи. |
| `onec.log.victorialogs.retry-base-delay-ms` | long | `1000` | Базовая задержка (мс) для экспоненциального backoff при retry. |
| `onec.log.victorialogs.cursor-retry-attempts` | int | `2` | Количество повторных попыток сохранения курсора. |
| `onec.log.victorialogs.cursor-retry-delay-ms` | long | `500` | Задержка (мс) между попытками сохранения курсора. |
| `onec.log.victorialogs.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker в OPEN. |
| `onec.log.victorialogs.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN перед переходом в HALF_OPEN. |
| `onec.log.victorialogs.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |
| `onec.log.victorialogs.nodes` | List | - | Список узлов для кластерной конфигурации. |

#### Конфигурация узлов VictoriaLogs

При использовании списка узлов (`onec.log.victorialogs.nodes`), каждый элемент списка имеет следующие поля:

| Поле | Тип | Описание |
| :--- | :--- | :--- |
| `host` | String | URL VictoriaLogs (например, `http://victorialogs-node-1:9428`). |
| `authenticationType` | String | Тип аутентификации: `NONE`, `BASIC`, `BEARER`. |
| `userName` | String | Имя пользователя для Basic Auth. |
| `password` | String | Пароль для Basic Auth. |
| `bearerToken` | String | Bearer токен. |
| `accountId` | String | AccountID для multi-tenancy (заголовок `AccountID`). |
| `projectId` | String | ProjectID для multi-tenancy (заголовок `ProjectID`). |
| `sslVerificationEnabled` | boolean | Включить проверку SSL-сертификата (по умолчанию `true`). |
| `truststorePath` | String | Путь к собственному truststore (PEM, JKS или PKCS12). |
| `truststorePassword` | String | Пароль truststore. |
| `connectTimeout` | Duration | Тайм-аут установки соединения (по умолчанию `10s`). |
| `responseTimeout` | Duration | Тайм-аут ожидания ответа (по умолчанию `30s`). |

#### Пример конфигурации VictoriaLogs

Минимальная конфигурация:

```yaml
onec:
  log:
    victorialogs:
      enabled: true
      url: http://localhost:9428
      cursor-file-path: /var/lib/1cexporter/cursors
```

С multi-tenancy:

```yaml
onec:
  log:
    victorialogs:
      enabled: true
      url: http://victorialogs:9428
      gzip-enabled: true
      account-id: "12345"
      project-id: "67890"
      cursor-file-path: /var/lib/1cexporter/cursors
```

### Настройки File (локальный файл)

Настройки для записи в локальные файлы.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.file.enabled` | boolean | `false` | Включает экспорт в локальные файлы. |
| `onec.log.file.output-directory` | String | - | Директория для записи файлов. |
| `onec.log.file.format` | String | `json` | Формат файлов: `json` (JSON Lines), `csv`, `log`. Значение чувствительно к регистру (валидация `^(json\|csv\|log)$`) — `JSON` будет отклонён. |
| `onec.log.file.max-file-size-mb` | long | `100` | Максимальный размер файла (МБ) перед ротацией. |
| `onec.log.file.rotation-enabled` | boolean | `true` | Включить ротацию файлов по размеру. |
| `onec.log.file.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |

#### Пример конфигурации File

```yaml
onec:
  log:
    file:
      enabled: true
      output-directory: /var/lib/1cexporter/export
      format: json
      max-file-size-mb: 200
      rotation-enabled: true
      cursor-file-path: /var/lib/1cexporter/cursors
```

### Настройки безопасности

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.security.users-file` | String | `onec-log-server/users.json` | Путь к файлу с учётными данными пользователей. Если файл не существует, он будет создан автоматически с пользователем `admin` и паролем `admin` по умолчанию. |

#### Ограничение частоты запросов (Rate Limiting)

Реализовано на Bucket4j (token bucket на клиента), выключено по умолчанию. Подробности и рекомендации — в [SECURITY.md](SECURITY.md#ограничение-частоты-запросов-rate-limiting).

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.rate-limit.enabled` | boolean | `false` | Включить ограничение частоты запросов. |
| `onec.log.rate-limit.capacity` | int | `100` | Ёмкость bucket-а (максимальный burst). |
| `onec.log.rate-limit.refill-tokens` | int | `100` | Количество токенов, добавляемых за период пополнения. |
| `onec.log.rate-limit.refill-period` | Duration | `1m` | Период пополнения токенов. |
| `onec.log.rate-limit.cache-max-size` | int | `10000` | Максимальное количество отслеживаемых клиентов (bucket-ов). |
| `onec.log.rate-limit.cache-expire-after-access` | Duration | `10m` | Время жизни неактивной записи в кэше bucket-ов. |

Файл `users.json` содержит массив пользователей в формате JSON:

```json
[
  {
    "username": "admin",
    "password": "$2a$10$...",
    "role": "ADMIN",
    "enabled": true
  }
]
```

В production-окружении (Docker) путь задаётся через переменную окружения:

```bash
ONEC_LOG_SECURITY_USERS_FILE=/app/users.json
```

### Настройки директорий логов (ClstFolders)

Список директорий, которые необходимо отслеживать. Обычно соответствует структуре хранения логов кластера 1С.

| Параметр | Тип | Описание |
| :--- | :--- | :--- |
| `onec.log.clst-folders[N].folder` | String | Путь к директории с логами (содержащей подпапки с GUID процессов или файлы .lgp). |
| `onec.log.clst-folders[N].templates` | List | Список шаблонов (масок) для обработки имен файлов (расширенная настройка). |

### Настройки метрик

Метрики экспортируются через Spring Boot Actuator и Micrometer.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `management.endpoints.web.exposure.include` | String | `health,info,prometheus,metrics` | Список эндпоинтов Actuator для экспорта. Значение по умолчанию задано в `onec-log-server/src/main/resources/application.properties`. |
| `management.endpoint.health.show-details` | String | `when_authorized` | Детализация `/actuator/health` показывается только аутентифицированным пользователям. |
| `management.endpoint.prometheus.enabled` | boolean | `true` | Включает эндпоинт Prometheus. |
| `management.metrics.tags.application` | String | - | Глобальный тег для всех метрик (например, имя приложения). |
| `onec.log.metrics.max-tracked-exporters` | int | `50` | Максимальное количество имён экспортеров с отдельными тегами; сверх лимита агрегируются под тегом `_overflow` для ограничения кардинальности Prometheus. |

## Spill Buffer: семантика, метрики и эксплуатация

Spill buffer (сохранение на диск) обеспечивает graceful degradation при недоступности storage backend. Когда хранилище недоступно (CircuitBreaker в состоянии OPEN или все попытки повтора исчерпаны), события автоматически сохраняются на диск в формате JSON Lines. При восстановлении доступности хранилища `SpillReplayService` периодически переотправляет сохранённые данные.

Справочник параметров — в разделе [Настройки Spill Buffer](#настройки-spill-buffer).

### RPO-семантика курсора (с 2.5)

С версии 2.5 spill **RPO-безопасен**: durable-курсор не продвигается мимо батча, который сброшен в spill, но ещё не проигран в хранилище. Это меняет несколько аспектов поведения:

- **Default-on.** Для удалённых бэкендов в режиме сервера `spill.enabled` по умолчанию включён. Для `File` spill **жёстко отключён** (общий диск — единая точка отказа; replay через тот же диск не имеет смысла).
- **Заморозка курсора.** Один spilled-батч удерживает курсор для всех последующих батчей (даже успешно записанных) до его replay — это и есть гарантия RPO=0. Признак проблемы — застрявший `onec_log_spill_pending_files` > 0 в течение длительного времени.
- **Рестарт до replay.** Persisted-курсор не ушёл за spill → источник перечитывается, потерь нет. Перечитываются и успешные «хвостовые» батчи → возможны дубли (для OS/ES гасятся `deterministic-ids`/qualifier-`_id`; для CH/HTTP — at-least-once).
- **Терминальная потеря (`LOST`).** Если spill упал/переполнен (или CB OPEN без spill), батч учитывается как потерянный (`onec_log_events_lost_total`) и курсор **двигается** — иначе пайплайн встал бы навсегда.
- **Eviction непроигранного файла** = потеря: учитывается в `onec_log_events_lost_total`, курсор продвигается (нет вечной заморозки).

### Рекомендации

- **Persistent Storage**: В production (Docker/Kubernetes) всегда монтируйте `onec.log.spill.directory` как persistent volume. Использование tmpdir приведёт к потере событий при перезагрузке контейнера.
- **Sizing**: При burst нагрузке увеличьте `max-size-mb` с учётом доступного дискового пространства и ожидаемого объёма событий.
- **Monitoring**: Мониторьте метрики `onec_log_spill_pending_files` и `onec_log_spill_pending_bytes` через Prometheus для отслеживания накопления; при RPO-safe spill длительно ненулевой `pending` означает застрявший курсор.
- **Replay Tuning**: При частых отключениях хранилища уменьшьте `replay-interval-seconds` для более активного восстановления. На стабильных системах можно увеличить для снижения нагрузки.

### Prometheus Метрики

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_events_spilled_total` | Counter | `destination` | Количество событий, сохранённых на диск при недоступности хранилища. |
| `onec_log_events_spill_replayed_total` | Counter | `destination` | Количество событий, успешно переотправленных с диска в хранилище. |
| `onec_log_events_spill_dropped_total` | Counter | `destination` | Количество событий, потерянных при переполнении буфера (если буфер полный и новые события поступают). |
| `onec_log_spill_pending_files` | Gauge | `destination` | Текущее количество файлов spill, ожидающих переотправки. |
| `onec_log_spill_pending_bytes` | Gauge | `destination` | Текущий размер буфера на диске в байтах. |
| `onec_log_spill_buffer_full_total` | Counter | `destination` | Количество отказов записи из-за переполнения буфера. Рост — сигнал увеличить `max-size-mb` или ускорить replay. |
| `onec_log_spill_evicted_files_total` | Counter | `destination`, `reason` (`ttl`/`size`) | Файлы, удалённые при cleanup. `size` — принудительная эвикция из-за лимита. |
| `onec_log_spill_replay_duration_seconds` | Timer (summary) | `destination` | Длительность проигрывания одного spill-файла обратно в primary storage. |

### Prometheus Alert Rules

Готовые правила поставляются в репозитории:

- [`dev/prometheus/rules-onec-log.yml`](../dev/prometheus/rules-onec-log.yml) — 8 alert rules:
  spill (`OnecLogSpillStarted`, `OnecLogSpillBacklogGrowing`, `OnecLogSpillBufferFull`,
  `OnecLogSpillReplayFailure`) и регрессионные (`OnecLogSpillReplaySlow`,
  `OnecLogMetricsCardinalityOverflow`, `OnecLogCircuitBreakerMeterLeak`, `OnecLogThreadStarvation`).
- [`dev/prometheus/recording-onec-log.yml`](../dev/prometheus/recording-onec-log.yml) —
  recording rules (`onec_log:overflow_ratio`, `onec_log:spill_backlog_growth_bps`,
  `onec_log:queue_latency_seconds`).
- [`docs/RUNBOOKS.md`](RUNBOOKS.md) — пошаговые инструкции по каждому alert.

Правила подключаются через `rule_files:` в [`dev/prometheus/prometheus.yml`](../dev/prometheus/prometheus.yml).

### Примеры конфигурации spill

Минимальная конфигурация:

```yaml
onec:
  log:
    spill:
      enabled: true
      directory: /var/lib/1cexporter/spill
```

Production-конфигурация с настройкой размеров и интервалов:

```yaml
onec:
  log:
    spill:
      enabled: true
      directory: /var/lib/1cexporter/spill
      max-size-mb: 2048
      replay-interval-seconds: 15
```

Docker Compose с persistent volume:

```yaml
services:
  1cexporter:
    image: 1cexporter:latest
    volumes:
      - spill_data:/var/lib/1cexporter/spill
    environment:
      - ONEC_LOG_SPILL_ENABLED=true
      - ONEC_LOG_SPILL_DIRECTORY=/var/lib/1cexporter/spill
      - ONEC_LOG_SPILL_MAX_SIZE_MB=2048

volumes:
  spill_data:
```

## Примеры конфигурации

### 1. Минимальная конфигурация (ClickHouse)

`application.properties`:

```properties
onec.log.enabled=true
onec.log.clst-folders[0].folder=/var/1c/logs/
onec.log.clickhouse.enabled=true
onec.log.clickhouse.url=jdbc:clickhouse://clickhouse-server:8123/logs_db
```

### 2. ClickHouse через HTTPS

```properties
onec.log.clickhouse.enabled=true
onec.log.clickhouse.url=jdbc:ch:https://clickhouse-server:8443/logs_db
onec.log.clickhouse.username=exporter
onec.log.clickhouse.password=${CLICKHOUSE_PASSWORD}
```

> **Примечание:** Для HTTPS-подключения к ClickHouse используйте префикс `jdbc:ch:https://`. При использовании самоподписанных сертификатов добавьте JVM-параметры: `-Djavax.net.ssl.trustStore=/path/to/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit`.

### 3. Production-конфигурация (ClickHouse + Метрики)

`application.yml`:

```yaml
onec:
  log:
    enabled: true
    portion: 5000
    writing-max-dop: 4
    collected-factor: 3
    reading-timeout: 5
    time-zone: Europe/Moscow
    clst-folders:
      - folder: "/mnt/share/1c-logs"
    clickhouse:
      enabled: true
      url: jdbc:clickhouse://clickhouse-cluster:8123/event_logs
      username: exporter
      password: ${CLICKHOUSE_PASSWORD}

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    health:
      show-details: always
  metrics:
    tags:
      application: 1cexporter
      environment: production
```

### 4. Отказоустойчивая конфигурация (Elasticsearch Cluster)

`application.yml`:

```yaml
onec:
  log:
    portion: 5000
    writing-max-dop: 4
    clst-folders:
      - folder: "/mnt/share/1c-logs-cluster-1"
      - folder: "/mnt/share/1c-logs-cluster-2"
    elasticsearch:
      enabled: true
      separation: "D"
      maximum-retries: 5
      max-retry-timeout-sec: 60
      nodes:
        - host: "es-node-1:9200"
          username: "elastic"
          password: "${ES_PASSWORD}"
        - host: "es-node-2:9200"
          username: "elastic"
          password: "${ES_PASSWORD}"
        - host: "es-node-3:9200"
          username: "elastic"
          password: "${ES_PASSWORD}"
```

### 5. Конфигурация OpenSearch

`application.yml`:

```yaml
onec:
  log:
    portion: 5000
    writing-max-dop: 4
    clst-folders:
      - folder: "/mnt/share/1c-logs"
    opensearch:
      enabled: true
      separation: "D"
      maximum-retries: 5
      max-retry-timeout-sec: 60
      nodes:
        - host: "https://os-node-1:9200"
          userName: "admin"
          password: "${OS_PASSWORD}"
          sslVerificationEnabled: true
        - host: "https://os-node-2:9200"
          userName: "admin"
          password: "${OS_PASSWORD}"
          sslVerificationEnabled: true
```

Пример с API Key:

```yaml
onec:
  log:
    opensearch:
      enabled: true
      nodes:
        - host: "https://opensearch.example.com:9200"
          apiKey: "your-api-key"
          id: "your-api-key-id"
          sslVerificationEnabled: true
```

### 6. Конфигурация Logstash

`application.yml`:

```yaml
onec:
  log:
    portion: 5000
    writing-max-dop: 2
    clst-folders:
      - folder: "/mnt/share/1c-logs"
    logstash:
      enabled: true
      separation: "D"
      maximum-retries: 3
      batch-timeout-sec: 60
      cursor-file-path: "/var/lib/1cexporter/cursors"
      nodes:
        - host: "logstash-node-1:5044"
          connectTimeout: "10s"
          socketTimeout: "30s"
        - host: "logstash-node-2:5044"
          connectTimeout: "10s"
          socketTimeout: "30s"
```

Минимальная конфигурация (один узел через `url`):

```yaml
onec:
  log:
    logstash:
      enabled: true
      url: localhost:5044
      cursor-file-path: /tmp/cursors
```

С TLS и собственным truststore (Logstash TCP input с `ssl_enabled => true`):

```yaml
onec:
  log:
    logstash:
      enabled: true
      cursor-file-path: /tmp/cursors
      nodes:
        - host: "logstash.example.com:5044"
          sslVerificationEnabled: true
          truststorePath: "/etc/1cexporter/truststore.p12"
          truststorePassword: "${TRUSTSTORE_PASSWORD}"
```

### 7. Режим исторической загрузки

Для однократной загрузки старых логов без ожидания новых:

```properties
onec.log.load-archive=true
onec.log.portion=20000
onec.log.skip-events-before-date=2023-01-01
```

## Интеграция с Prometheus и Grafana

### Конфигурация Prometheus

Добавьте job в `prometheus.yml`:

```yaml
scrape_configs:
  - job_name: '1cexporter'
    metrics_path: '/actuator/prometheus'
    scrape_interval: 15s
    static_configs:
      - targets: ['1cexporter:8080']
        labels:
          application: '1cexporter'
```

### Доступные метрики

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_events_exported_total` | Counter | `destination` | Общее количество экспортированных событий. |
| `onec_log_export_duration_seconds` | Timer | `destination` | Время экспорта пакета. Включает `count`, `sum`, `max` и гистограмму. |
| `onec_log_events_read_total` | Counter | `source` | Общее количество прочитанных и конвертированных событий. |
| `onec_log_read_duration_seconds` | Timer | `source` | Время чтения и конвертации событий. |
| `onec_log_events_lost_total` | Counter | `destination` | Количество потерянных событий после исчерпания попыток повтора. |
| `onec_log_delivery_lag_seconds` | Timer | `destination` | Лаг доставки: от времени события (в журнале) до его записи в хранилище. Конвертация времени — настроенной `time-zone`. |
| `onec_log_ingest_lag_seconds` | Timer | `destination` | Лаг чтения: от времени события до его прочтения из источника. Вместе с delivery-lag разделяет задержку источника и доставки. |
| `onec_log_parser_errors_total` | Counter | `file`, `reason` | Ошибки парсинга (`LogParseException`) при чтении `.lgp`/`.lgf`. Кардинальность ограничена bounded-кэшем. |
| `onec_log_queue_size` / `onec_log_queue_capacity` | Gauge | `exporter` | Текущий размер и ёмкость внутренней очереди producer→consumer. |
| `onec_log_queue_blocked_total` | Counter | `exporter` | Сколько раз producer блокировался на полной очереди (backpressure). |
| `onec_log_query_executed_total` | Counter | `destination` | Количество выполненных запросов Query API. |
| `onec_log_query_duration_seconds` | Timer | `destination` | Время выполнения запроса. |
| `onec_log_query_errors_total` | Counter | `destination` | Количество ошибок запросов. |
| `onec_log_cursor_failures_total` | Counter | `destination` | Количество ошибок сохранения курсора. |
| `onec_log_events_spilled_total` | Counter | `destination` | Количество событий, сохранённых на диск при недоступности хранилища. |
| `onec_log_events_spill_replayed_total` | Counter | `destination` | Количество событий, переотправленных с диска. |
| `onec_log_events_spill_dropped_total` | Counter | `destination` | Количество событий, потерянных при переполнении буфера. |
| `onec_log_events_spilled_exported_total` | Counter | `destination` | События, доставленные в хранилище после проигрывания из spill (подмножество `spill_replayed`, подтверждённое хранилищем). |
| `onec_log_spill_pending_files` | Gauge | `destination` | Текущее количество pending spill файлов. |
| `onec_log_spill_pending_bytes` | Gauge | `destination` | Текущий размер pending spill файлов в байтах. |
| `onec_log_spill_buffer_full_total` | Counter | `destination` | Количество отказов записи из-за переполнения буфера. |
| `onec_log_spill_evicted_files_total` | Counter | `destination`, `reason` (`ttl`/`size`) | Spill-файлы, удалённые при cleanup. |
| `onec_log_spill_replay_duration_seconds` | Timer | `destination` | Длительность проигрывания одного spill-файла. |
| `onec_log_export_batch_size` | Distribution Summary | `exporter` | Распределение фактических размеров батчей записи (перцентили 0.5/0.95/0.99). |
| `onec_log_metrics_tracked_exporters` | Gauge | — | Количество имён экспортёров с отдельными тегами (см. `max-tracked-exporters`). |
| `onec_log_circuit_breaker_*` | Gauge/Counter | `destination` | Состояние и переходы CircuitBreaker. `onec_log_circuit_breaker_state`: `0` = CLOSED, `1` = OPEN, `2` = HALF_OPEN. |

**Метрики парсера** (`onec-log-parser`, регистрируются через `MicrometerParserMetrics`):

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_parser_events_parsed_total` | Counter | `file` | Успешно разобранные события. |
| `onec_log_parser_events_skipped_total` | Counter | `file` | Пропущенные события (например, отфильтрованные по `skip-events-before-date`). |
| `onec_log_parser_parse_duration_seconds` | Timer | `file` | Длительность разбора одного события. |
| `onec_log_parser_cache_hit_rate` | Gauge | `lgf_path` | Hit rate Caffeine-кэша справочников `.lgf`. |
| `onec_log_parser_cache_size` | Gauge | `lgf_path` | Размер кэша `.lgf`. |
| `onec_log_parser_cache_evictions` | Gauge | `lgf_path` | Количество вытеснений из кэша `.lgf`. |
| `onec_log_reader_lock_wait_seconds` | Timer | `file` | Время ожидания блокировки ридера (`ReentrantLock`/`StampedLock`). |

**Метрики конвертера** (`onec-log-converter`, через `MicrometerConverterMetrics`):

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_converter_duration_seconds` | Timer | `file` | Длительность конвертации AST → `EventLogItem`. |
| `onec_log_converter_reference_timeout_total` | Counter | `file` | Тайм-ауты разрешения ссылок (`onec.log.converter.reference-resolution-timeout-sec`). |
| `onec_log_converter_failures_total` | Counter | `file` | Ошибки конвертации. |

**Метрики менеджера экспортёров** (`onec-log-manager`, через `ManagerMetrics`):

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_manager_exporters_started_total` | Counter | — | Запуски экспортёров. |
| `onec_log_manager_exporters_stopped_total` | Counter | — | Остановки экспортёров. |
| `onec_log_manager_exporters_errors_total` | Counter | — | Ошибки жизненного цикла экспортёров. |
| `onec_log_manager_exporters_active` | Gauge | — | Количество активных экспортёров. |
| `onec_log_manager_config_reloads_total` | Counter | — | Перечитывания конфигурации (`ClstWatcher`, реестр экспортёров). |

**Метрики rate limiting** (`onec-log-server`, доступны при `onec.log.rate-limit.enabled=true`):

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_ratelimit_rejected_total` | Counter | — | Запросы, отклонённые с HTTP 429. |
| `onec_log_ratelimit_cache_size` | Gauge | — | Количество отслеживаемых bucket-ов (клиентов). |

### Распределённая трассировка

`EventLogExporter` инструментирован Micrometer Observation API. При подключённом трейсинге
(Micrometer Tracing + экспортёр — OTLP/Zipkin) создаются спаны:

| Спан | Родитель | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.export.session` | — | `destination` | Сессия экспорта (время жизни экземпляра экспортёра). |
| `onec.log.export.write` | `onec.log.export.session` | `destination` | Запись одного батча. Родитель задаётся явно, поэтому trace-контекст переживает передачу батча из producer-потока в виртуальный writer-поток. |

Если `ObservationRegistry` — no-op (трейсинг не сконфигурирован), инструментация уходит в fast path без накладных расходов.

### Пример Grafana Dashboard

Импортируйте следующий JSON для базового дашборда:

```json
{
  "title": "1C Exporter Metrics",
  "panels": [
    {
      "title": "Events Exported Rate",
      "type": "graph",
      "targets": [
        {
          "expr": "rate(onec_log_events_exported_total[5m])",
          "legendFormat": "{{destination}}"
        }
      ]
    },
    {
      "title": "Export Duration (p99)",
      "type": "graph",
      "targets": [
        {
          "expr": "histogram_quantile(0.99, rate(onec_log_export_duration_seconds_bucket[5m]))",
          "legendFormat": "p99"
        }
      ]
    },
    {
      "title": "Total Events Exported",
      "type": "stat",
      "targets": [
        {
          "expr": "sum(onec_log_events_exported_total)"
        }
      ]
    }
  ]
}
```

### Docker Compose с полным стеком мониторинга

```yaml
services:
  1cexporter:
    image: 1cexporter:latest
    build: .
    ports:
      - "8080:8080"
    volumes:
      - /path/to/1c/logs:/logs:ro
    environment:
      - ONEC_LOG_ENABLED=true
      - ONEC_LOG_CLICKHOUSE_ENABLED=true
      - ONEC_LOG_CLICKHOUSE_URL=jdbc:clickhouse://clickhouse:8123/default
      - ONEC_LOG_SECURITY_USERS_FILE=/app/users.json
      - MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,metrics,prometheus

  clickhouse:
    image: clickhouse/clickhouse-server:latest
    ports:
      - "8123:8123"
    volumes:
      - clickhouse_data:/var/lib/clickhouse

  prometheus:
    image: prom/prometheus:latest
    ports:
      - "9090:9090"
    volumes:
      - ./prometheus.yml:/etc/prometheus/prometheus.yml
    command:
      - '--config.file=/etc/prometheus/prometheus.yml'

  grafana:
    image: grafana/grafana:latest
    ports:
      - "3000:3000"
    environment:
      - GF_SECURITY_ADMIN_PASSWORD=admin
    volumes:
      - grafana_data:/var/lib/grafana

volumes:
  clickhouse_data:
  grafana_data:
```

## Troubleshooting

### Проверка подключения к ClickHouse

```bash
curl -s "http://clickhouse:8123/?query=SELECT%201"
```

### Проверка метрик

```bash
curl -s "http://localhost:8080/actuator/prometheus" | grep onec_log
```

### Логирование

Для отладки включите детальное логирование:

```properties
logging.level.com.onec.log=DEBUG
logging.level.com.clickhouse=DEBUG
```
