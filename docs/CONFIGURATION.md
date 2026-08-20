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
| `onec.log.reading-timeout` | int | `5` | Тайм-аут чтения (в секундах) при ожидании новых событий в режиме Live. **2.8:** до этой версии значение уходило в читатель без пересчёта и трактовалось как миллисекунды — при дефолте ожидание длилось 5 мс вместо 5 с. См. [RUNBOOKS.md](RUNBOOKS.md), раздел «Апгрейд 2.7 → 2.8». |
| `onec.log.rotation-drain-timeout-ms` | long | `2000` | Сколько миллисекунд дочитывать старый `.lgp` после появления нового, прежде чем принудительно переключиться. 1С дописывает в старый файл некоторое время после ротации; дренаж ждёт чистого конца потока, но не дольше этого тайм-аута. Истечение сопровождается WARN и счётчиком `onec_log_reader_rotation_forced_total`. |
| `onec.log.time-zone` | String | *пусто* | Временная зона логов (например, `Europe/Moscow`). Если пусто, используется системная. |
| `onec.log.skip-events-before-date` | Date | 1970-01-01 | Пропускать все события до указанной даты. |

### Настройки планировщика виртуальных потоков

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.scheduler-parallelism` | int (1…32767) | *availableProcessors* | Количество carrier threads для планировщика виртуальных потоков (`jdk.virtualThreadScheduler.parallelism`). Определяет сколько виртуальных потоков могут физически выполняться на CPU одновременно. Требует перезапуск. Читается из файлов конфигурации, переменных окружения, `-D` и командной строки (см. врезку ниже). Верхняя граница — `ForkJoinPool.MAX_CAP`: при большем значении JVM роняет подсистему виртуальных потоков при первом использовании. |

> **2.8, источники значения и предупреждение при старте.** До 2.8 свойство читалось **только** из переменных
> окружения, `-D` и командной строки: обработчик окружения отрабатывал раньше загрузки файлов конфигурации,
> поэтому значение из `application.yml` / `application.properties` молча игнорировалось. Теперь оно читается
> и оттуда — то есть при обновлении настройка, годами лежавшая в файле без эффекта, **начнёт действовать**.
>
> Чтобы это не прошло незамеченным, при значении **меньше** количества доступных процессоров и источнике,
> который раньше игнорировался, в лог пишется WARN. Предупреждение миграционное и будет убрано в 2.9;
> оно не появляется, если значение задано через `-D`/env/CLI (для них поведение не менялось) или если оно
> не занижает параллелизм.
>
> Невалидное значение (не целое, меньше 1 или больше 32767) из файла конфигурации на время 2.8 **не роняет старт**:
> пишется WARN с указанием значения и источника, применяется JVM-дефолт. Из `-D`/env/CLI такое значение
> по-прежнему приводит к отказу старта. С 2.9 поведение станет строгим везде.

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
| `onec.log.spill.close-drain-timeout-ms` | long | `2000` | Сколько мс `close()` держит spill-буфер открытым для записей, уже отданных хранилищу. `0` — не ждать. **Верхняя граница, а не квота:** фактический потолок — остаток от `shutdown.graceful-timeout-sec + force-timeout-sec` на момент дренажа; если бюджет уже израсходован, дренаж пропускается. |

Развёрнутое описание семантики (RPO, заморозка курсора, метрики, alert rules) — в разделе
[Spill Buffer: семантика, метрики и эксплуатация](#spill-buffer-семантика-метрики-и-эксплуатация).

### Настройки сервера

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `server.port` | int | `8080` | Порт HTTP-сервера. Переменная окружения: `SERVER_PORT`. |
| `onec.log.server.health-check-timeout-sec` | int | `5` | Бюджет одного витка health-проверки (сек): накрывает и создание клиента, и саму проверку. Допустимый диапазон — `1..3600`: значение уходит в клиентские таймауты миллисекундами, а их приёмники `int`. |
| `onec.log.server.health-refresh-interval-sec` | int | `15` | Период фонового обновления health клиентских хранилищ (ClickHouse/ES/OpenSearch). |
| `onec.log.server.test-connection-timeout-sec` | int | `10` | Тайм-аут (сек) для тестирования подключения к хранилищу. |
| `onec.log.server.config-file` | String | `config.json` | Путь к файлу конфигурации (JSON, сохраняется из UI). |
| `onec.log.server.storages-file` | String | `storages.json` | Путь к файлу конфигурации хранилищ. |
| `onec.log.server.exporters-file` | String | `exporters.json` | Путь к файлу реестра экспортеров. |
| `onec.log.server.trust-forwarded-headers` | boolean | `false` | Читать `X-Forwarded-For`/`X-Real-IP`. Включать только если перед приложением действительно стоит обратный прокси. |
| `onec.log.server.trusted-proxies` | List&lt;String&gt; | пусто | Адреса и CIDR-блоки прокси перед приложением, напр. `10.0.0.0/8,192.168.0.0/16`. Некорректная запись роняет старт. |
| `onec.log.server.max-forwarded-hops` | int | `10` | Потолок длины цепочки `X-Forwarded-For` (`1..50`). Более длинная отбрасывается целиком, клиентом считается непосредственный пир. |
| `onec.log.server.exporter-revival-interval-ms` | long | `60000` | Интервал (мс) между попытками перезапуска (revival) остановленных экспортеров. Экспортёры, остановленные через `POST /api/exporters/stop`, ревайвал **не поднимает** — см. ниже. |

#### Определение клиентского IP за обратным прокси

Клиентский IP попадает в аудит-журнал и служит ключом rate limiting, поэтому подделка
`X-Forwarded-For` даёт и обход лимита, и ложную запись в аудите.

Цепочка `X-Forwarded-For` растёт **слева направо**: каждый прокси дописывает справа адрес, с
которого получил запрос. Значит крайний левый элемент — это то, что прислал клиент, а крайний
правый дописан нашим непосредственным пиром. Резолвер идёт **справа налево**, пропуская адреса,
попадающие в `trusted-proxies`; первый недоверенный и есть клиент.

| Конфигурация | Поведение |
| :--- | :--- |
| `trust-forwarded-headers=false` (по умолчанию) | Заголовки игнорируются, используется адрес соединения |
| `true`, `trusted-proxies` пусто | Модель «один прокси»: берётся **крайний правый** элемент |
| `true`, `trusted-proxies` задан | Обход справа налево до первого недоверенного адреса |

Особые случаи:

- **вся цепочка доверенная** — возвращается адрес соединения, а не крайний левый элемент (так же
  поступает `RemoteIpValve` в Tomcat). Иначе внутренний хост мог бы объявить себя любым адресом
  доверенного диапазона;
- **непосредственный пир не входит в `trusted-proxies`** — заголовок игнорируется целиком: то,
  что прислал недоверенный пир, ничем не лучше того, что прислал клиент;
- **мусор вместо адреса, цепочка длиннее `max-forwarded-hops` или заголовок длиннее 2048 символов** —
  используется адрес соединения. Принимаются только IP-литералы (с портом и в скобках тоже),
  идентификаторы RFC 7239 (`_hidden`, `unknown`) отбрасываются.

> **Изменение поведения при апгрейде на 2.8:** раньше при `trust-forwarded-headers=true` брался
> крайний **левый** элемент — полностью подконтрольный клиенту. Если вы полагались на это
> значение, задайте `trusted-proxies`. См. [RUNBOOKS.md](RUNBOOKS.md#апгрейд-27--28-security-hardening-сервера).

#### Семантика `/actuator/health` для клиентских хранилищ

Индикаторы ClickHouse, Elasticsearch и OpenSearch **не ходят в бэкенд на каждый запрос**: проверку
выполняет фоновый поток, а эндпоинт отдаёт последний снимок. Так сделано потому, что
`/actuator/health/**` открыт `permitAll`, а синхронная проверка без таймаута подвешивала каждую
пробу — под liveness-пробами это self-DoS.

Что из этого следует для эксплуатации:

- ответ может быть устаревшим на `health-refresh-interval-sec`; фактический возраст всегда виден в
  детали **`lastUpdateSeconds`** — на неё и надо смотреть, если статус кажется неправдоподобным;
- до первого завершённого обновления статус — **`UNKNOWN`**, а не `UP`: показывать здоровье,
  которого никто не проверял, нельзя. Проверьте, как ваш оркестратор трактует `UNKNOWN` в
  liveness/readiness-пробах;
- если проверка не уложилась в `health-check-timeout-sec`, снимок становится `DOWN` с
  `error=timeout`. Зависшая проверка не отменяется (прервать блокирующий сокет нечем) — вместо этого
  пропускаются следующие витки, пока она не завершится сама;
- индикатор ClickHouse держит **собственный пул** из двух соединений (`ClickHouseHealthPool`) и не
  участвует в общих пулах экспортёров. Иначе он мог бы создать общий пул раньше экспортёров и
  навязать им свои настройки — см. «Конкурентность записи и пул соединений».

#### Формат `exporters.json`: поле `suppressedKeys`

Каждая регистрация хранит список ключей, остановленных оператором вручную:

```json
{
  "id": "a1b2c3",
  "type": "folder",
  "folder": "/opt/1c/cluster",
  "storageIds": ["ch-main"],
  "enabled": true,
  "suppressedKeys": ["/opt/1c/cluster/db-accounting|ch-main"]
}
```

Ключи применяются при старте приложения **до** подъёма любого экспортёра и снимаются через
`POST /api/exporters/start`. Список хранится именно ключами, а не отдельным статусом регистрации:
`/stop` останавливает одну инфобазу, а folder-регистрация покрывает их много — статус на регистрацию
после рестарта погасил бы всю папку.

Ключ, форма которого — голый путь (без `|storageId`), подавляет все экспортёры этого пути, **включая
те storageId, которые добавят позже**. Ключи выбывших storage вычищаются при обновлении регистрации:
иначе они молча сработали бы, когда storage вернут с тем же id.

Файл редактируется руками только при остановленном сервере — реестр держит его в памяти и
перезаписывает целиком.

### Настройки Query API

Параметры бэкенда поиска событий, используемого веб-интерфейсом и `GET /api/events`.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.query.preferred-storage` | StorageType | *пусто* | Предпочитаемый бэкенд для Query API: `CLICKHOUSE`, `ELASTICSEARCH`, `OPENSEARCH`. Если не задан — порядок fallback: ClickHouse > Elasticsearch > OpenSearch. |
| `onec.log.query.max-export-records` | int | `1000000` | Максимальное количество записей при экспорте через Query API. |
| `onec.log.query.max-search-offset` | int | `100000` | Максимальное смещение `page * size` для `GET /api/events`. Превышение → 400 с указанием лимита. Экспорта не касается. |
| `onec.log.query.circuit-breaker-failure-threshold` | int | `5` | Количество ошибок для перехода CircuitBreaker Query API в OPEN. |
| `onec.log.query.circuit-breaker-wait-duration-sec` | int | `30` | Время ожидания (сек) в состоянии OPEN. |
| `onec.log.query.circuit-breaker-permitted-calls-in-half-open` | int | `2` | Количество пробных вызовов в состоянии HALF_OPEN. |

**Про `max-search-offset`.** Ограничение бьёт по deep pagination: смещение в миллиарды записей
превращает один GET в очень дорогой запрос к хранилищу, повторяемый сколько угодно раз, и доступно
любому пользователю с ролью `USER`. Значения «0 = без ограничения» здесь нет намеренно, в отличие от
`max-export-records`: без проверки смещение снова переполняло бы `int`. Если пользователям нужны
глубокие выборки — это задача для `GET /api/events/export`, который читает пакетами и не платит за
смещение.

### Настройки ClickHouse

Настройки для записи в базу данных ClickHouse.

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.clickhouse.enabled` | boolean | `false` | Включает экспорт в ClickHouse. |
| `onec.log.clickhouse.url` | String | - | JDBC URL подключения. HTTP: `jdbc:clickhouse://host:8123/db`, HTTPS: `jdbc:ch:https://host:8443/db`. Также поддерживается `jdbc:ch://` (HTTP). |
| `onec.log.clickhouse.username` | String | - | Имя пользователя базы данных. |
| `onec.log.clickhouse.password` | String | - | Пароль пользователя. |
| `onec.log.clickhouse.max-concurrent-writes` | int | `20` | Максимальное количество одновременных операций записи в ClickHouse. Ограничивает нагрузку на БД и предотвращает исчерпание carrier threads. **Автоматически урезается** до `pool-max-size - 1` — см. «Конкурентность записи и пул соединений» ниже. |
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

#### Конкурентность записи и пул соединений

Три настройки ограничивают запись в ClickHouse на разных уровнях, и их надо согласовывать:

| Настройка | Что ограничивает | Область |
| :--- | :--- | :--- |
| `onec.log.writing-max-dop` | сколько writer-потоков экспортёра пишут одновременно | на экспортёр |
| `onec.log.clickhouse.max-concurrent-writes` | сколько записей пропускает семафор хранилища | на экземпляр storage |
| `onec.log.clickhouse.pool-max-size` | сколько соединений выдаёт HikariCP | **на пару (URL, база)** |

Рекомендация: `writing-max-dop <= max-concurrent-writes <= pool-max-size - 1`.

**Семафор урезается автоматически.** Пропускать больше писателей, чем в пуле соединений, throughput
не увеличивает: излишек превращается в ожидание в `getConnection()` длиной до
`pool-connection-timeout-ms` (30 с), которое приходит как `SQLException` и засчитывается
CircuitBreaker'ом как отказ бэкенда — полностью здоровый ClickHouse может открыть breaker. Поэтому
при старте эффективное значение урезается до `pool-max-size - 1`, о чём пишется WARN. Одно
соединение резервируется не для красоты: чтение и запись курсора берут соединение **мимо** семафора,
и семафор, равный размеру пула, голодит курсор, а не писателей.

**Пул создаёт первый пришедший.** `SHARED_POOLS` ключуется парой (URL, база); клиент, подключившийся
первым, создаёт пул со своими настройками, а последующие только увеличивают счётчик ссылок — их
`pool-max-size` игнорируется. Обычно на пул приходится один storage (каждая инфобаза пишет в свою
базу), но если два экспортёра смотрят в одну базу, суммарная конкурентность может превысить пул. Этот
случай урезать нельзя — каждый экземпляр видит только свой лимит, — поэтому он логируется WARN с
числом экземпляров, делящих пул.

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
| `onec.log.logstash.url` | String | - | Адрес Logstash TCP Input в формате `host:port` (например, `localhost:5044`). Если порт опущен — используется `5044`. IPv6 — в скобках: `[::1]:5044`. Принимаются также `tcp://host:port` и legacy-форма `http(s)://host:port` (см. ниже). |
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

> **Форма хранилищ в UI валидирует `url` по типу хранилища.** `POST /api/storages` применяет тот же
> набор схем, что и файл конфигурации: для Logstash это `host:port` (порт можно опустить — тогда
> `5044`), `tcp://host:port` и legacy-форма `http(s)://host:port`. Раньше поле проверялось одним
> правилом на все восемь типов, поэтому в UI порт приходилось указывать всегда, а `jdbc:`-адрес
> проходил для Loki и наоборот.
>
> Уже сохранённые хранилища при этом не проверяются: валидация выполняется только на запись, и старт
> с несоответствующим `url` в `storages.json` не ломается. Но отредактировать такую запись — даже
> несвязанное поле — не получится, пока `url` не приведён к форме своего типа. Практически это
> касается только конфигураций, которые и так были нерабочими: проверка подключения отвергала их
> и раньше.

> **2.8, схема в `url` — legacy-форма.** До 2.8 валидация принимала в `onec.log.logstash.url` **только**
> адрес со схемой (`http://logstash:5044`), а документированный `host:port` отвергал — контекст не поднимался.
> Теперь принимаются обе формы плюс `tcp://host:port`, но схема остаётся **декоративной**: соединение
> в любом случае обычный TCP, схема отбрасывается при подключении. В частности, `https://` **не включает
> шифрование** — TLS задаётся `sslVerificationEnabled` и truststore на узле. На старте такая конфигурация
> пишет WARN. Рекомендуемая форма — `host:port`; поддержка схемы сохраняется для совместимости и может быть
> убрана в 3.0.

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
| `onec.log.file.fsync` | boolean | `true` | Форсировать каждый батч на диск (`FileChannel.force`) до завершения записи. См. «Долговечность File-хранилища» ниже. |
| `onec.log.file.cursor-file-path` | String | *temp dir* | Путь к директории для хранения файла курсора. |

#### Долговечность File-хранилища (RPO)

У File-хранилища **нет spill-буфера**: он писал бы на тот же диск, который и отказывает, поэтому
`SpillStorageFactoryDecorator` его намеренно не оборачивает. Запасного канала доставки нет — вся
долговечность держится на порядке записи.

Курсор пишется синхронно (`RandomAccessFile("rwd")`) в любом случае. Если данные при этом остаются в
page cache, курсор может указывать **за** события, которых на диске нет: при отключении питания или
панике ядра они пропадают, а на рестарте экспорт продолжится с позиции за ними — тихий gap, который
ничем не отслеживается. При обычном завершении процесса (kill, штатная остановка) потери нет:
страницы принадлежат ОС и будут сброшены ею.

`onec.log.file.fsync=true` (по умолчанию) закрывает это окно: каждый батч форсируется на устройство
**до** того, как экспортёр подтвердит watermark, а при создании файла форсируется ещё и directory
entry родительского каталога. На Windows fsync каталога не поддерживается и пропускается (DEBUG в
логе) — на NTFS directory entry журналируется и так.

Цена — один fsync на батч, не на строку. Учтите, что File-хранилище пишет на виртуальных потоках, а
файловый I/O в Loom блокирует несущий поток целиком: при большом числе File-экспортёров это упирается
в parallelism планировщика виртуальных потоков. Если пропускная способность важнее RPO, поставьте
`fsync: false` — при старте будет одна строка INFO о том, что гарантия отключена.

Настройка **глобальная**: она применяется и к хранилищам, заведённым оператором через UI
(`storages.json`), в отличие от остальных File-параметров, которые там задаются на каждое хранилище.
Пер-хранилищного оверрайда нет — долговечность считается свойством диска хоста, а не назначения.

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
      fsync: true
      cursor-file-path: /var/lib/1cexporter/cursors
```

### Настройки безопасности

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `onec.log.security.users-file` | String | `onec-log-server/users.json` | Путь к файлу с учётными данными пользователей. Если файл не существует, он будет создан автоматически с пользователем `admin` и паролем `admin` по умолчанию, с правами `rw-------`; файл, оставшийся от прежних версий с более широкими правами, сужается при старте. Подробности — в [SECURITY.md](SECURITY.md#защита-файлов). |

| `onec.log.security.lockout.enabled` | boolean | `true` | Блокировать учётную запись после серии неудачных входов. |
| `onec.log.security.lockout.max-attempts` | int | `5` | Число неудач в пределах окна до блокировки. |
| `onec.log.security.lockout.window` | Duration | `15m` | Окно, в котором накапливаются неудачи. |
| `onec.log.security.lockout.lockout-duration` | Duration | `15m` | Насколько блокируется учётная запись. |

Блокировка ведётся **по имени пользователя**, а не по IP: per-IP лимит выключен по умолчанию и
обходится сменой адреса, тогда как подбор пароля вынужден раз за разом называть один и тот же
аккаунт. Проверка выполняется **до** сверки пароля, поэтому заблокированная учётная запись не
тратит BCrypt-cost. Состояние хранится в памяти — рестарт снимает блокировки, это и есть путь
восстановления (см. [RUNBOOKS.md](RUNBOOKS.md#учётная-запись-заблокирована-подбором)).

#### Сессионная cookie

| Параметр | Тип | По умолчанию | Описание |
| :--- | :--- | :--- | :--- |
| `server.servlet.session.cookie.secure` | boolean | `true` | Помечать сессионную cookie флагом `Secure`. При `true` браузер не сохраняет её, полученную по открытому HTTP, — вход в UI по `http://` перестаёт работать. Переменная окружения: `SERVER_SERVLET_SESSION_COOKIE_SECURE`. |
| `server.servlet.session.cookie.same-site` | String | `lax` | Политика SameSite. `strict` не используется намеренно: ломает возврат после form-login и SockJS-хендшейк `/ws-status`. |
| `server.servlet.session.cookie.http-only` | boolean | `true` | Запрет доступа к cookie из JavaScript. |

Для локальной разработки без TLS выключите только `secure`:

```bash
SERVER_SERVLET_SESSION_COOKIE_SECURE=false
```

В production предпочтительнее оставить значение по умолчанию и терминировать TLS на reverse
proxy — см. [SECURITY.md](SECURITY.md#reverse-proxy-с-https) и раздел апгрейда в
[RUNBOOKS.md](RUNBOOKS.md#апгрейд-27--28-security-hardening-сервера).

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
| `onec.log.rate-limit.ipv6-prefix-length` | int | `64` | Длина префикса, по которой группируются IPv6-клиенты при выборе bucket-а (`1..128`). Одному абоненту штатно выдаётся целый `/64`, без группировки лимит не сработает ни разу. На IPv4 не влияет. |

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
| `management.endpoint.health.show-details` | String | `when_authorized` | Детализация `/actuator/health` показывается только аутентифицированным пользователям. Сам эндпоинт открыт для проб; `prometheus` требует роли ADMIN, `info` и `metrics` — аутентификации (см. [SECURITY.md](SECURITY.md#эндпоинты-actuator)). |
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
- **Брошенный на forced-shutdown батч (`ABANDONED`).** Если запись не уложилась в бюджет `shutdown.force-timeout-sec`, а writer обёрнут в spill-декоратор, экспортёр не учитывает исход и **не** подтверждает watermark: декоратор доведёт батч до спилла или до учёта потери сам, когда запись завершится. Курсор останавливается перед этим батчем, события перечитываются на рестарте (at-least-once). Дедлайн останавливает взятие **новых** батчей; уже начатая запись ограничена собственными таймаутами хранилища — для Logstash и HTTP-бэкендов (Loki/Alloy/VictoriaLogs), которые блокируют вызывающий поток, бюджет на неё не действует.
- **С 2.8.x «доведёт до спилла» стало обычным исходом, а не везением.** `close()` декоратора закрывает spill-буфер последним и перед этим ждёт незавершённые записи (`spill.close-drain-timeout-ms`). Заспиллено это уже после остановки реплея, поэтому файл доставляется **следующим** стартом. Окно не исчезло: при исчерпании бюджета (`onec_log_spill_drain_timeout_total`) исход прежний — `lost`.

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
| `onec_log_spill_drain_timeout_total` | Counter | `destination` | **Сколько раз** spill-буфер был закрыт, пока записи оставались в полёте (ожидание истекло, бюджета не было, либо остановку прервали) — их батчи уже не спиллятся. Единица — событие, а не объём: сравнивать с `events_lost` (события) нельзя. Истёкший бюджет без записей в полёте счётчик не двигает. Рост — поднять `close-drain-timeout-ms`, а при пометке `cut short by the ... close budget` или строке `Skipping ...` — `onec.log.shutdown.*`. |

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
    rotation-drain-timeout-ms: 2000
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
    # Эндпоинт требует роли ADMIN
    basic_auth:
      username: admin
      password_file: /etc/prometheus/scrape_password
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
| `onec_log_events_lost_total` | Counter | `destination`, `exporter` | Безвозвратно потерянные события. Инкрементируют только `EventLogExporter` и `FallbackEventLogWriter` — хранилища исход не учитывают. Единица учёта — батч экспортёра. |
| `onec_log_events_discarded_total` | Counter | `destination`, `exporter`, `reason` | События, отброшенные до назначения dispatch-номера (`reason`: `shutdown`, `queue_full_on_cancel`). Watermark за них не двигался, поэтому при персистентном курсоре они перечитываются после рестарта — но это не гарантия доставки: ротация `.lgp` до рестарта делает их реальной потерей. |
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
| `onec_log_reader_rotation_forced_total` | Counter | `file` | Ротации `.lgp`, принудительно завершённые по тайм-ауту `rotation-drain-timeout-ms`: старый файл ещё писался в момент переключения, его хвост потерян. Единственный исход ротации с потенциальной потерей данных — на него стоит алертить. |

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

**Метрики аутентификации** (`onec-log-server`):

| Метрика | Тип | Теги | Описание |
| :--- | :--- | :--- | :--- |
| `onec_log_auth_failures_total` | Counter | — | Неудачные попытки аутентификации (включая неизвестные имена пользователей). |
| `onec_log_auth_lockouts_total` | Counter | — | Срабатывания блокировки учётной записи. |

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
curl -s -u admin:password "http://localhost:8080/actuator/prometheus" | grep onec_log
```

### Логирование

Для отладки включите детальное логирование:

```properties
logging.level.com.onec.log=DEBUG
logging.level.com.clickhouse=DEBUG
```
