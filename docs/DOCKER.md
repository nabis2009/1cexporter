# Docker

## Обзор образов

| Файл | Назначение | Base image | Артефакт |
|---|---|---|---|
| `Dockerfile` | JVM server | `eclipse-temurin:25-jre` | `onec-log-server-*-exec.jar` |
| `Dockerfile.native-linux` | Native CLI (GraalVM) | `distroless/base-debian12:nonroot` | `/onec-log-cli` binary |
| `Dockerfile.ci-release` | CI-образ (Java + Node + Maven) | `node:20-bookworm-slim` | — |
| `Dockerfile.ci-docker` | CI Docker-in-Docker + cosign | `docker:27` | — |
| `Dockerfile.graalvm-base` | Базовый образ native-image для CI (с `findutils`) | задаётся через `--build-arg SOURCE` | — |

## Быстрый старт

### На готовом образе (рекомендуется)

```bash
# Linux — один раз, чтобы каталог был доступен пользователю контейнера (uid 1001):
mkdir -p config && sudo chown 1001:1001 config

docker compose -f compose.hub.yaml up -d
```

Стартует за секунды, ничего не собирает. Подробности — в разделе
[Готовый образ из Docker Hub](#готовый-образ-из-docker-hub).

### Сборка из исходников

```bash
docker compose up -d
```

Это соберёт образ из `Dockerfile` (Maven-сборка всех модулей внутри контейнера, несколько минут)
и запустит сервер на порту 8080.

## Готовый образ из Docker Hub

Образ публикуется как [`nabi911/onec-log-server`](https://hub.docker.com/r/nabi911/onec-log-server).

### Теги

| Тег | Источник | Назначение |
|---|---|---|
| `latest` | ветка `main` | Последний стабильный релиз |
| `<version>` | git-тег, напр. `2.8.0` | Конкретная версия — используйте в production |
| `beta`, `develop` | ветка `develop` | Предрелизные сборки (включая `2.9.0-beta.*`) |

Архитектура — только `linux/amd64`. На arm64-хостах (Apple Silicon) требуется явное указание
платформы: `--platform linux/amd64` для `docker run` и `platform: linux/amd64` в compose
(в `compose.hub.yaml` уже прописано).

> **Публикация в Docker Hub автоматическая.** CI (`build-push-app-image`) пушит и подписывает
> образ в Harbor, после чего внешняя репликация Harbor автоматически зеркалирует его в
> `nabi911/onec-log-server` вместе с cosign-подписями (`sha256-<digest>.sig`) в течение 2–3 минут
> после релизного коммита (подробнее — [RUNBOOKS.md, «Репликация образа Harbor → Docker Hub»](RUNBOOKS.md#репликация-образа-harbor--docker-hub)).
> В списке тегов на Hub также видны служебные staging-теги `ci-<job id>` (из фазы до подписи)
> и артефакты подписей `sha256-*.sig` — их для запуска использовать не нужно.

### Запуск

Через compose (файл `compose.hub.yaml` в корне проекта; флаг `-f` обязателен, так как
автоматически подхватывается только `compose.override.yaml`):

```bash
docker compose -f compose.hub.yaml up -d
docker compose -f compose.hub.yaml ps      # ожидаем статус (healthy)
```

Через `docker run` — тег указывайте явно:

```bash
mkdir -p config
docker run -d --name 1cexporter \
  --platform linux/amd64 \
  -p 8080:8080 \
  -v "$PWD/config:/config" \
  -e ONEC_LOG_SECURITY_USERS_FILE=/config/users.json \
  -e ONEC_LOG_SERVER_STORAGES_FILE=/config/storages.json \
  -e ONEC_LOG_SERVER_CONFIG_FILE=/config/config.json \
  -e ONEC_LOG_SERVER_EXPORTERS_FILE=/config/exporters.json \
  -e ONEC_LOG_SPILL_DIRECTORY=/config/spill \
  -e ONEC_LOG_LOGSTASH_CURSOR_FILE_PATH=/config/cursors/logstash \
  -e ONEC_LOG_LOKI_CURSOR_FILE_PATH=/config/cursors/loki \
  -e ONEC_LOG_ALLOY_CURSOR_FILE_PATH=/config/cursors/alloy \
  -e ONEC_LOG_VICTORIALOGS_CURSOR_FILE_PATH=/config/cursors/victorialogs \
  -e ONEC_LOG_FILE_CURSOR_FILE_PATH=/config/cursors/file \
  nabi911/onec-log-server:2.8.0
```

> **Конфигурация без тома эфемерна.** `users.json`, `storages.json`, `exporters.json`,
> `config.json` и ключ шифрования `.storages.key` создаются рядом друг с другом
> (`.storages.key` кладётся рядом со `storages.json`). Если не смонтировать под них том
> и не переопределить пути через `ONEC_LOG_*_FILE`, всё это останется в writable-слое
> контейнера и пропадёт при `docker compose down` или смене тега — вместе с учётными
> записями и зашифрованными паролями хранилищ.

> **Теги `2.5.0` и более ранние не стартуют без тома.** В них каталог `/app`
> принадлежит `root`, а процесс работает под `uid 1001`, поэтому попытка создать
> `/app/users.json` падает:
> ```
> java.nio.file.AccessDeniedException: /app/users123456789.tmp
>   → IllegalStateException: Failed to write users file: /app/users.json
> ```
> (имя временного файла случайное — ищите по маске `users*.tmp`)
> Обход — ровно тот, что показан выше: том на `/config` плюс переопределение `ONEC_LOG_*_FILE`.
> Начиная с **2.8.0** на Docker Hub (и в `latest`; в исходниках исправлено с 2.6.0, теги
> `2.6.x`/`2.7.0` на Hub не публиковались) это исправлено: `/app` и `/config` принадлежат
> пользователю `app`, контейнер стартует и без тома. Монтировать том всё равно нужно —
> иначе конфигурация, spill-буфер и файловые курсоры эфемерны.

### Отличия от образа из корневого `Dockerfile`

Опубликованный образ собирается не корневым `Dockerfile`, а runtime-only Dockerfile'ом,
который генерируется в CI на стадии `build-image`. Отсюда различия:

| | Корневой `Dockerfile` | Образ с Docker Hub |
|---|---|---|
| Тюнинг JVM | `JAVA_HEAP_OPTS`, `JAVA_OPTS`, `JAVA_EXTRA_OPTS` | Только `JAVA_TOOL_OPTIONS` — ENTRYPOINT в exec-форме, шелла нет (на Java 25+ для `--add-modules` обязательна форма с `=`) |
| JVM-флаги по умолчанию | `JAVA_HEAP_OPTS` (`-Xms256m -Xmx512m`) + `JAVA_OPTS` (`--add-modules=jdk.incubator.vector`, `-XX:+ExitOnOutOfMemoryError`, лимиты metaspace/direct/code cache, heap dump) | Только `--add-modules=jdk.incubator.vector` в `ENTRYPOINT` (чтобы пользовательский `JAVA_TOOL_OPTIONS` его не затирал; лимиты памяти и `ExitOnOutOfMemoryError` при необходимости задаются через `JAVA_TOOL_OPTIONS`) |
| `HEALTHCHECK` в образе | Есть (через `curl`) | Нет; `curl` и `wget` не установлены |
| Проверка здоровья | Готова из коробки | Задаётся в compose (в `compose.hub.yaml` — через `bash` и `/dev/tcp`, т.к. `/bin/sh` это `dash`) |
| Каталоги `/app/logs`, `/app/spill` | Создаются | Отсутствуют (создаётся `/config`) |
| Пользователь | `onec` (uid 1001) | `app` (uid 1001) |

Пример тюнинга памяти для Hub-образа:

```bash
docker run -e JAVA_TOOL_OPTIONS="-Xms256m -Xmx512m -XX:+ExitOnOutOfMemoryError" ... nabi911/onec-log-server:2.8.0
```

## Build args

| Аргумент | По умолчанию | Описание |
|---|---|---|
| `BUILD_IMAGE` | `maven:3-eclipse-temurin-25` | Образ для сборки |
| `RUNTIME_IMAGE` | `eclipse-temurin:25-jre` | Образ для запуска |
| `MAVEN_REPO_URL` | _(пусто)_ | URL Reposilite mirror для кеширования зависимостей |

Пример сборки с кастомным mirror:

```bash
docker build --build-arg MAVEN_REPO_URL=https://repo.example.com -t 1cexporter .
```

## Переменные окружения

Все настройки приложения задаются через переменные окружения с префиксом `ONEC_LOG_*`.

| Переменная | Описание | Пример |
|---|---|---|
| `ONEC_LOG_ENABLED` | Включить экспорт | `true` |
| `ONEC_LOG_PORTION` | Размер пакета событий | `5000` |
| `ONEC_LOG_WRITING_MAX_DOP` | Макс. параллельность записи | `2` |
| `ONEC_LOG_CLICKHOUSE_ENABLED` | Включить экспорт в ClickHouse | `true` |
| `ONEC_LOG_CLICKHOUSE_URL` | JDBC URL ClickHouse | `jdbc:clickhouse://clickhouse:8123/logs` |
| `ONEC_LOG_SPILL_DIRECTORY` | Каталог disk spill-буфера (по умолчанию — системный temp; для prod задавайте персистентный том) | `/app/spill` |
| `ONEC_LOG_{LOGSTASH,LOKI,ALLOY,VICTORIALOGS,FILE}_CURSOR_FILE_PATH` | Каталоги файлов курсора для файловых бэкендов (по умолчанию — системный `/tmp`; для prod задавайте персистентный том) | `/config/cursors/loki` |
| `ONEC_LOG_SECURITY_USERS_FILE` | Путь к файлу пользователей (по умолчанию `/app/users.json`) | `/config/users.json` |
| `ONEC_LOG_SERVER_STORAGES_FILE` | Путь к `storages.json` (по умолчанию рабочий каталог `/app`) | `/config/storages.json` |
| `ONEC_LOG_SERVER_CONFIG_FILE` | Путь к `config.json` | `/config/config.json` |
| `ONEC_LOG_SERVER_EXPORTERS_FILE` | Путь к `exporters.json` | `/config/exporters.json` |
| `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` | Actuator endpoints | `health,metrics,prometheus` |

Полный список — см. [CONFIGURATION.md](CONFIGURATION.md).

## JVM-параметры

Корневой `Dockerfile` определяет JVM-параметры через переменные окружения, которые можно переопределять при запуске контейнера.

> **Относится только к образу из корневого `Dockerfile`.** Там ENTRYPOINT запускается через
> `sh -c`, поэтому переменные разворачиваются шеллом. В образе с Docker Hub ENTRYPOINT задан
> в exec-форме (`["java","--add-modules=jdk.incubator.vector","-jar","app.jar"]`), шелла нет, и
> `JAVA_HEAP_OPTS` / `JAVA_OPTS` / `JAVA_EXTRA_OPTS` **игнорируются** — используйте
> `JAVA_TOOL_OPTIONS`, которую читает сама JVM (при передаче `--add-modules` через
> `JAVA_TOOL_OPTIONS` на Java 25+ обязательна форма с `=`, иначе JVM не стартует).
> См. [Готовый образ из Docker Hub](#готовый-образ-из-docker-hub).

### Переменные JVM

| Переменная | По умолчанию | Назначение |
|---|---|---|
| `JAVA_HEAP_OPTS` | `-Xms256m -Xmx512m` | Размер heap (чаще всего переопределяется) |
| `JAVA_OPTS` | См. таблицу ниже | Основные JVM-флаги |
| `JAVA_EXTRA_OPTS` | _(пусто)_ | Дополнительные флаги пользователя |

Порядок применения: `java $JAVA_HEAP_OPTS $JAVA_OPTS $JAVA_EXTRA_OPTS -jar app.jar`.

### JVM-флаги по умолчанию (JAVA_OPTS)

| Флаг | Описание |
|---|---|
| `--add-modules=jdk.incubator.vector` | Включение incubator Vector API (SIMD-ускорение парсинга) |
| `-XX:MaxMetaspaceSize=192m` | Ограничение metaspace (защита от утечки classloader-ов) |
| `-XX:MaxDirectMemorySize=128m` | Ограничение direct memory (NIO-буферы HTTP-клиентов) |
| `-XX:ReservedCodeCacheSize=128m` | Размер code cache для JIT-компилятора |
| `-XX:+ExitOnOutOfMemoryError` | Завершение JVM при OOM (для перезапуска контейнера оркестратором) |
| `-XX:+HeapDumpOnOutOfMemoryError` | Создание heap dump при OOM |
| `-XX:HeapDumpPath=/app/logs/` | Директория для heap dump |
| `-XX:NativeMemoryTracking=summary` | Трекинг native memory (доступно через `jcmd <pid> VM.native_memory`) |
| `-XX:-OmitStackTraceInFastThrow` | Полные stack traces после JIT-оптимизации |

### Примеры переопределения

Увеличение heap до 1 GB:

```bash
docker run -e JAVA_HEAP_OPTS="-Xms512m -Xmx1g" 1cexporter
```

Включение GC-логирования:

```bash
docker run -e JAVA_EXTRA_OPTS="-Xlog:gc*:file=/app/logs/gc.log:time,level:filecount=5,filesize=20m" 1cexporter
```

### Рекомендации по memory limits

Worst case native memory footprint: heap (512 MB) + metaspace (192 MB) + direct (128 MB) + code cache (128 MB) + threads/GC (~50 MB) ~ **1010 MB**.

```bash
docker run --memory 1.2g 1cexporter
```

При увеличении heap пропорционально увеличивайте лимит контейнера.

## Volumes

| Путь в контейнере | Назначение | Режим | Используется по умолчанию |
|---|---|---|---|
| `/app/logs` | Heap dumps, GC-логи (`-XX:HeapDumpPath=/app/logs/`) | `rw` | да (каталог создаётся в корневом образе) |
| `/app/spill` | Disk spill buffer (см. ниже) | `rw` | **только если задан** `ONEC_LOG_SPILL_DIRECTORY=/app/spill` |
| `/logs` | Журналы регистрации 1С (`.lgp`, `.lgf`) | `ro` | нет — конвенция; реальные пути задаются в конфигурации экспортёра |
| `/config` | JSON-файлы сервера (`storages.json`, `config.json`, `exporters.json`) и `users.json` | `rw` | нет — по умолчанию пишутся в рабочий каталог `/app`; чтобы вынести их сюда, переопределите пути (см. ниже) |
| `/config/cursors` | Файлы курсоров Logstash, Loki, Alloy, VictoriaLogs и File | `rw` | **только если заданы** `ONEC_LOG_<TYPE>_CURSOR_FILE_PATH` (иначе пишутся в `/tmp`, см. ниже) |

> **Важно про spill.** Дисковый spill-буфер включён по умолчанию (`onec.log.spill.enabled=true`).
> Если `ONEC_LOG_SPILL_DIRECTORY` **не задан**, буфер пишется в системный temp-каталог
> (`java.io.tmpdir`, обычно `/tmp`). Это означает потерю данных при рестарте контейнера
> (и тем более при `tmpfs: /tmp`). Для production **обязательно** задавайте
> `ONEC_LOG_SPILL_DIRECTORY` на персистентный том.

> **Важно про файловые курсоры.** ClickHouse, Elasticsearch и OpenSearch хранят курсор
> в самом хранилище, а **Logstash, Loki, Alloy, VictoriaLogs и File** — на локальной ФС.
> Если `ONEC_LOG_{LOGSTASH,LOKI,ALLOY,VICTORIALOGS,FILE}_CURSOR_FILE_PATH` не заданы,
> курсоры пишутся в `/tmp` (`java.io.tmpdir`) и пропадают при `docker compose down`,
> смене тега или `tmpfs: /tmp` — после перезапуска экспортёр читает журнал с начала
> и отправляет уже выгруженное повторно (healthcheck курсоров при этом остаётся `UP`).
> Задавайте отдельные подкаталоги на томе (`/config/cursors/<type>`). При переносе
> существующих курсоров из `/tmp` учитывайте смену имени файла: `/tmp/<type>-cursor-<name>.json`
> переносится в `/config/cursors/<type>/<name>-cursor.json`.

> **Важно про конфиги.** По умолчанию `storages.json`, `config.json`, `exporters.json`
> и `users.json` создаются/перезаписываются в рабочем каталоге `/app`. Чтобы вынести их
> на отдельный том, переопределите пути и смонтируйте том как `rw`:
> `ONEC_LOG_SERVER_STORAGES_FILE`, `ONEC_LOG_SERVER_CONFIG_FILE`,
> `ONEC_LOG_SERVER_EXPORTERS_FILE`, `ONEC_LOG_SECURITY_USERS_FILE`.

Пример расширенного compose:

```yaml
services:
  1cexporter:
    build: .
    ports:
      - "8080:8080"
    volumes:
      - /path/to/1c/logs:/logs:ro
      - ./config:/config
      - ./spill:/app/spill
    environment:
      ONEC_LOG_ENABLED: "true"
      ONEC_LOG_PORTION: 5000
      ONEC_LOG_CLICKHOUSE_ENABLED: "true"
      ONEC_LOG_CLICKHOUSE_URL: jdbc:clickhouse://clickhouse:8123/default
      # Персистентный spill-буфер (иначе пишется в /tmp и теряется при рестарте)
      ONEC_LOG_SPILL_DIRECTORY: /app/spill
      # Персистентные курсоры файловых бэкендов (иначе пишутся в /tmp)
      ONEC_LOG_LOGSTASH_CURSOR_FILE_PATH: /config/cursors/logstash
      ONEC_LOG_LOKI_CURSOR_FILE_PATH: /config/cursors/loki
      ONEC_LOG_ALLOY_CURSOR_FILE_PATH: /config/cursors/alloy
      ONEC_LOG_VICTORIALOGS_CURSOR_FILE_PATH: /config/cursors/victorialogs
      ONEC_LOG_FILE_CURSOR_FILE_PATH: /config/cursors/file
      # Вынести JSON-конфиги и пользователей на том /config (rw)
      ONEC_LOG_SERVER_STORAGES_FILE: /config/storages.json
      ONEC_LOG_SERVER_CONFIG_FILE: /config/config.json
      ONEC_LOG_SERVER_EXPORTERS_FILE: /config/exporters.json
      ONEC_LOG_SECURITY_USERS_FILE: /config/users.json
```

## Порты

| Порт | Назначение |
|---|---|
| `8080` | Web UI, REST API, Actuator (health, metrics, prometheus) |

## Healthcheck

Способ проверки зависит от того, какой образ используется:

### Для образа с Docker Hub (`nabi911/onec-log-server`)

В Hub-образе **нет `curl` и `wget`** (и встроенного `HEALTHCHECK` в образе тоже нет),
а `/bin/sh` — это `dash`, который не поддерживает `/dev/tcp`. Поэтому используйте форму `CMD`
с явным вызовом `bash` (уже прописано в `compose.hub.yaml`):

```yaml
healthcheck:
  test: ["CMD", "bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080; printf 'GET /actuator/health HTTP/1.0\r\n\r\n' >&3; grep -q '\"status\":\"UP\"' <&3"]
  interval: 30s
  timeout: 5s
  retries: 3
  start_period: 40s
```

### Для образа из корневого `Dockerfile`

В корневом `Dockerfile` установлен `curl` и уже объявлен встроенный `HEALTHCHECK`
(`curl --fail http://localhost:8080/actuator/health`, интервал 30 с, `start-period` 40 с).
При необходимости его можно переопределить в compose:

```yaml
healthcheck:
  test: ["CMD", "curl", "-sf", "http://localhost:8080/actuator/health"]
  interval: 5s
  timeout: 5s
  retries: 30
  start_period: 40s
```

> **Не используйте `curl` в healthcheck с Hub-образом** — контейнер гарантированно получит статус
> `unhealthy` (`exec: "curl": executable file not found`).

## Подпись образа

CI (`build-push-app-image` → `ci/sign-image.sh`) подписывает образ в Harbor через
cosign. Подпись ставится **на digest**, поэтому одна подпись покрывает все теги
сборки (`latest`, `beta`, `develop`, `<version>`).

Ключ — `cosign.pub` в корне репозитория, тот же, которым подписан `SHA256SUMS`
у релизных ассетов (см. [README, «Проверка целостности и подлинности»](../README.md)).

```bash
cosign verify --key cosign.pub --insecure-ignore-tlog=true \
  harbor.example.ru/1cexporter/onec-log-server@sha256:<digest>

# digest конкретного тега:
docker buildx imagetools inspect harbor.example.ru/1cexporter/onec-log-server:latest
```

`--insecure-ignore-tlog=true` обязателен: подписи намеренно не выгружаются в
Rekor (`--tlog-upload=false`), потому что из закрытого контура сборки
`rekor.sigstore.dev` недоступен. Без флага `cosign verify` упадёт на поиске
записи в transparency log.

> В проекте Harbor включена политика **Безопасность развертывания → Cosign**:
> неподписанный артефакт не скачивается вообще — ни по тегу, ни по digest.
> Поэтому приведённый выше `docker buildx imagetools inspect …:latest` на
> неподписанном теге вернёт `412 Precondition Failed`. Что делать, если под
> плавающим тегом оказался неподписанный образ —
> [RUNBOOKS.md, «Harbor: 412 при push образа»](RUNBOOKS.md).

> Образы на Docker Hub реплицируются из Harbor **вместе с cosign-подписями**
> (`sha256-<digest>.sig`) и проверяются тем же публичным ключом `cosign.pub`:
> ```bash
> cosign verify --key cosign.pub --insecure-ignore-tlog=true \
>   nabi911/onec-log-server@sha256:<digest>
> ```

## Security hardening (production)

Runtime-образ `Dockerfile` запускает процесс под непривилегированным
пользователем `onec` (uid/gid `1001`). Для production дополнительно
рекомендуется:

```yaml
services:
  1cexporter:
    image: 1cexporter:latest
    read_only: true             # корневая ФС read-only
    tmpfs:
      - /tmp                    # JVM temp (NB: spill и курсоры сюда НЕ направляем — tmpfs стирается при рестарте)
    cap_drop:
      - ALL                     # убрать все Linux capabilities
    security_opt:
      - no-new-privileges:true  # запрет setuid-эскалации
    user: "1001:1001"           # проверка что процесс не root
    volumes:
      - ./logs:/app/logs        # persistent heap dumps / GC-логи
      - ./spill:/app/spill      # persistent spill buffer
      - ./config:/config        # storages.json / config.json / exporters.json / users.json / cursors/
    environment:
      # ОБЯЗАТЕЛЬНО: иначе spill пишется в /tmp (tmpfs) и теряется при рестарте
      ONEC_LOG_SPILL_DIRECTORY: /app/spill
      # ОБЯЗАТЕЛЬНО для Logstash/Loki/Alloy/VictoriaLogs/File: иначе курсоры уходят в /tmp (tmpfs)
      # и при каждом рестарте экспорт начинается с начала журнала
      ONEC_LOG_LOGSTASH_CURSOR_FILE_PATH: /config/cursors/logstash
      ONEC_LOG_LOKI_CURSOR_FILE_PATH: /config/cursors/loki
      ONEC_LOG_ALLOY_CURSOR_FILE_PATH: /config/cursors/alloy
      ONEC_LOG_VICTORIALOGS_CURSOR_FILE_PATH: /config/cursors/victorialogs
      ONEC_LOG_FILE_CURSOR_FILE_PATH: /config/cursors/file
      # При read_only рабочий каталог /app недоступен на запись — выносим записываемые
      # JSON-файлы и users.json на том /config
      ONEC_LOG_SERVER_STORAGES_FILE: /config/storages.json
      ONEC_LOG_SERVER_CONFIG_FILE: /config/config.json
      ONEC_LOG_SERVER_EXPORTERS_FILE: /config/exporters.json
      ONEC_LOG_SECURITY_USERS_FILE: /config/users.json
    mem_limit: 1g
    pids_limit: 200
    restart: unless-stopped
```

При `read_only: true` корневая ФС (включая рабочий каталог `/app`) недоступна на запись,
поэтому необходимо одновременно:

1. Смонтировать как `rw`-тома все каталоги, в которые пишет приложение:
   - `/app/logs` — heap dumps / GC-логи (`-XX:HeapDumpPath=/app/logs/`);
   - `/app/spill` — disk spill-буфер, и **обязательно** указать на него
     `ONEC_LOG_SPILL_DIRECTORY` (по умолчанию spill идёт в `/tmp`, который смонтирован
     как `tmpfs` → данные теряются при рестарте);
   - `/config` — для `storages.json`, `config.json`, `exporters.json`, `users.json` и
     подкаталогов `/config/cursors/<type>` для курсоров файловых бэкендов (без
     `ONEC_LOG_*_CURSOR_FILE_PATH` курсоры тоже уходят в `/tmp` → `tmpfs` стирает их на
     каждом рестарте, и экспорт начинается с начала журнала).
2. Переопределить пути записываемых файлов на эти тома через `ONEC_LOG_SERVER_*_FILE`,
   `ONEC_LOG_SECURITY_USERS_FILE` и `ONEC_LOG_*_CURSOR_FILE_PATH`. Без первых двух сервер
   не сможет создать `users.json` (по умолчанию `/app/users.json`, создаётся при первом старте)
   и сохранять конфигурацию из web UI.

## Native Image (CLI)

`Dockerfile.native-linux` собирает нативный бинарник CLI через GraalVM:

```bash
docker build -f Dockerfile.native-linux -t 1cexporter-cli .
```

Запуск:

```bash
docker run --rm -v /path/to/logs:/logs:ro 1cexporter-cli \
  export /logs/log.lgp --format=json
```

Подробнее — см. [NATIVE-IMAGE.md](NATIVE-IMAGE.md).

## Smoke-test compose

Файл `smoke-test/compose.smoke-test.yaml` содержит полный стек для интеграционного тестирования:

- ClickHouse
- Elasticsearch
- OpenSearch
- Logstash (TCP input, порт `5045`, прямое подключение)
- Grafana Loki
- Grafana Alloy (через nginx reverse proxy)
- VictoriaLogs

Скрипт `smoke-test/smoke-test.sh` создаёт по одному хранилищу и экспортёру на каждый из этих
7 бэкендов и проверяет доступность страниц UI. Хранилище `File` в smoke-тесте не задействовано.

Используется в CI для smoke-тестов. Может служить reference для настройки production-окружения.
