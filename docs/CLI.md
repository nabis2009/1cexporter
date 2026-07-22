# Интерфейс командной строки (CLI)

`onec-log-cli` — это инструмент командной строки для выполнения операций с журналами 1С:Предприятие без запуска полного серверного приложения. Он полезен для разового экспорта, конвертации файлов или диагностики.

## Общий синтаксис

```bash
java -jar onec-log-cli.jar [COMMAND] [OPTIONS] [ARGUMENTS]
```

> **Примечание:** Собранный артефакт версионируется и называется `onec-log-cli-<version>.jar` (например, `onec-log-cli-2.5.0.jar`). В примерах ниже для краткости используется `onec-log-cli.jar`.

## Доступные команды

### `export`

Экспортирует данные из файла журнала 1С (`.lgp`) в стандартный вывод (stdout) или во внешнее хранилище.

**Синтаксис:**

```bash
export [OPTIONS] <sourcePath>
```

**Аргументы:**

* `<sourcePath>`: **(Обязательный)** Путь к исходному файлу журнала (`.lgp`).
  * *Примечание:* В родительской директории `.lgp` файла должен находиться файл словаря `1Cv8.lgf` для корректной расшифровки метаданных (файлы `.lgp` обычно располагаются в подпапках вида `rphost_1234/`, а `1Cv8.lgf` — в корневой директории логов).

**Опции:**

* `-f`, `--format`: Формат вывода (используется только для target=stdout).
  * Допустимые значения: `json`, `csv`, `log`.
  * Значение по умолчанию: `json`.
* `-t`, `--target`: Цель экспорта.
  * Допустимые значения: `stdout`, `clickhouse`, `elasticsearch`, `opensearch`, `logstash`, `loki`, `alloy`, `victorialogs`.
  * Значение по умолчанию: `stdout`.
* `--batch-size`: Размер пакета (batch) для экспорта в хранилище.
  * Значение по умолчанию: `1000`.
* `--write-timeout`: Таймаут записи одного пакета в хранилище (в секундах).
  * Значение по умолчанию: `60`.

**Опции ClickHouse:**

* `--ch-url`: URL подключения к ClickHouse. HTTP: `jdbc:clickhouse://localhost:8123/default`, HTTPS: `jdbc:ch:https://localhost:8443/default`. Также поддерживается `jdbc:ch://` (HTTP).
* `--ch-truststore`: Путь к файлу truststore для SSL-подключения к ClickHouse (JKS или PKCS12; PEM не поддерживается).
* `--ch-truststore-password`: Пароль для truststore ClickHouse.

**Опции Elasticsearch:**

* `--es-hosts`: Список хостов Elasticsearch через запятую (например, `http://localhost:9200`).
* `--es-index`: Имя индекса в Elasticsearch.
* `--es-user`: Имя пользователя (для Basic Auth).
* `--es-password`: Пароль (для Basic Auth).
* `--es-apikey`: API Key (альтернатива Basic Auth).
* `--es-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--es-deterministic-ids`: Использовать детерминированный `_id` документа (`<fileName>_<endPosition>`) для exactly-once dedup на retry. По умолчанию `false` — Elasticsearch автогенерирует `_id`, что даёт ~10–20% выше throughput. Включать только когда строго требуется exactly-once.
* `--es-refresh-interval`: `index.refresh_interval` для index template (применяется только к новым индексам). Формат — единицы времени ES (`30s`, `1m`) или `-1`. По умолчанию `30s`.

**Опции OpenSearch:**

* `--os-hosts`: Список хостов OpenSearch через запятую (например, `https://localhost:9200`).
* `--os-index`: Имя индекса в OpenSearch.
* `--os-user`: Имя пользователя (для Basic Auth).
* `--os-password`: Пароль (для Basic Auth).
* `--os-apikey`: API Key (формат: `id:key` или только `key`).
* `--os-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--os-deterministic-ids`: Использовать детерминированный `_id` документа (`<fileName>_<endPosition>`) для exactly-once dedup на retry. По умолчанию `false` — OpenSearch автогенерирует `_id`, что даёт ~10–20% выше throughput. Включать только когда строго требуется exactly-once.
* `--os-refresh-interval`: `index.refresh_interval` для index template (применяется только к новым индексам). Формат — единицы времени OS (`30s`, `1m`) или `-1`. По умолчанию `30s`.

**Опции Logstash:**

* `--ls-hosts`: Список хостов Logstash **TCP Input** через запятую в формате `host:port` (например, `localhost:5044`). Порт по умолчанию — `5044`.
* `--ls-index`: Префикс имени индекса для Logstash (передаётся в поле `@metadata.index`).
* `--ls-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--ls-cursor-file`: Путь к файлу курсора (по умолчанию: `.logstash-cursor` в текущей директории).

> **Примечание:** Экспорт идёт через TCP Input plugin с кодеком `json_lines` (fire-and-forget, без ACK).
> Аутентификация не поддерживается — TCP input в Logstash её не предоставляет.

**Опции Loki:**

* `--loki-url`: URL Loki Push API (например, `http://localhost:3100`).
* `--loki-user`: Имя пользователя (для HTTP Basic Auth).
* `--loki-password`: Пароль (для HTTP Basic Auth).
* `--loki-bearer-token`: Bearer-токен (например, API-ключ Grafana Cloud).
* `--loki-tenant-id`: Tenant ID для multi-tenancy (заголовок `X-Scope-OrgID`).
* `--loki-insecure`: Отключить проверку SSL-сертификата.
* `--loki-cursor-file`: Путь к файлу курсора (по умолчанию: `.loki-cursor` в текущей директории).
* `--loki-protobuf`: Использовать формат Protobuf + Snappy вместо JSON + GZIP для Loki Push API.

**Опции Alloy:**

* `--alloy-url`: URL Alloy OTLP HTTP endpoint (например, `http://localhost:4318`).
* `--alloy-user`: Имя пользователя (для HTTP Basic Auth).
* `--alloy-password`: Пароль (для HTTP Basic Auth).
* `--alloy-bearer-token`: Bearer-токен.
* `--alloy-insecure`: Отключить проверку SSL-сертификата.
* `--alloy-cursor-file`: Путь к файлу курсора (по умолчанию: `.alloy-cursor` в текущей директории).

**Опции VictoriaLogs:**

* `--vl-url`: URL VictoriaLogs (например, `http://localhost:9428`).
* `--vl-user`: Имя пользователя (для HTTP Basic Auth).
* `--vl-password`: Пароль (для HTTP Basic Auth).
* `--vl-bearer-token`: Bearer-токен.
* `--vl-account-id`: Account ID для multi-tenancy.
* `--vl-project-id`: Project ID для multi-tenancy.
* `--vl-insecure`: Отключить проверку SSL-сертификата.
* `--vl-cursor-file`: Путь к файлу курсора (по умолчанию: `.victorialogs-cursor` в текущей директории).
* `--vl-gzip`: Включить GZIP-сжатие для VictoriaLogs. Значение по умолчанию: `true`.
* `--vl-msg-field`: Значение query-параметра `_msg_field` для VictoriaLogs.
* `--vl-time-field`: Значение query-параметра `_time_field` для VictoriaLogs.
* `--vl-stream-fields`: Значение query-параметра `_stream_fields` для VictoriaLogs (через запятую).

**Примеры использования:**

1. **Экспорт в JSON (stdout):**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp > output.json
   ```

2. **Экспорт в CSV (stdout):**

   ```bash
   java -jar onec-log-cli.jar export -f csv /var/1c/logs/20231025000000.lgp > output.csv
   ```

3. **Экспорт в LOG формат (syslog-like):**

   ```bash
   java -jar onec-log-cli.jar export -f log /var/1c/logs/20231025000000.lgp
   ```

   Пример вывода:

   ```text
   2024-01-15T10:30:00+03:00 [ERROR] SessionStartFailed user="admin" computer="SRV01" app="1CV8" session=12345 comment="Connection timeout"
   2024-01-15T10:30:05+03:00 [INFO] SessionStarted user="operator" computer="WS001" app="1CV8C" session=12346
   ```

4. **Экспорт в ClickHouse:**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target clickhouse \
     --ch-url "jdbc:clickhouse://localhost:8123/default"
   ```

5. **Экспорт в ClickHouse (HTTPS):**

   Предпочтительный способ — задать truststore через выделенные опции `--ch-truststore` / `--ch-truststore-password` (поддерживаются JKS и PKCS12):

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target clickhouse \
     --ch-url "jdbc:ch:https://clickhouse-server:8443/default?user=default&password=secret" \
     --ch-truststore /path/to/truststore.p12 \
     --ch-truststore-password changeit
   ```

   Альтернативно truststore можно задать через системные свойства JVM:

   ```bash
   java -Djavax.net.ssl.trustStore=/path/to/truststore.p12 \
        -Djavax.net.ssl.trustStorePassword=changeit \
        -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target clickhouse \
     --ch-url "jdbc:ch:https://clickhouse-server:8443/default?user=default&password=secret"
   ```

6. **Экспорт в Elasticsearch:**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target elasticsearch \
     --es-hosts "http://localhost:9200" \
     --es-index "onec-logs" \
     --es-user "elastic" \
     --es-password "changeme"
   ```

7. **Экспорт в OpenSearch:**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target opensearch \
     --os-hosts "https://localhost:9200" \
     --os-index "onec-logs" \
     --os-user "admin" \
     --os-password "admin"
   ```

8. **Экспорт в OpenSearch с API Key:**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target opensearch \
     --os-hosts "https://opensearch.example.com:9200" \
     --os-index "onec-logs" \
     --os-apikey "api-key-id:api-key-secret"
   ```

9. **Экспорт в OpenSearch (без проверки SSL, для разработки):**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target opensearch \
     --os-hosts "https://localhost:9200" \
     --os-index "onec-logs" \
     --os-user "admin" \
     --os-password "admin" \
     --os-insecure
   ```

10. **Экспорт в Logstash:**

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target logstash \
     --ls-hosts "localhost:5044" \
     --ls-index "onec-logs"
   ```

11. **Экспорт в Logstash (TLS без проверки сертификата, для разработки):**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target logstash \
      --ls-hosts "localhost:5044" \
      --ls-index "onec-logs" \
      --ls-insecure
    ```

12. **Экспорт в Logstash с несколькими узлами и файлом курсора:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target logstash \
      --ls-hosts "ls-1:5044,ls-2:5044" \
      --ls-cursor-file "/var/lib/1cexporter/cursor.json"
    ```

13. **Экспорт в Loki:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target loki \
      --loki-url "http://localhost:3100"
    ```

14. **Экспорт в Loki с Basic Auth и tenant ID:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target loki \
      --loki-url "https://loki.example.com:3100" \
      --loki-user "admin" \
      --loki-password "secret" \
      --loki-tenant-id "my-tenant"
    ```

15. **Экспорт в Loki с Bearer-токеном (Grafana Cloud):**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target loki \
      --loki-url "https://logs-prod.grafana.net" \
      --loki-bearer-token "glc_eyJ..."
    ```

16. **Экспорт в Alloy (Grafana Alloy OTLP):**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target alloy \
      --alloy-url "http://localhost:4318"
    ```

17. **Экспорт в Alloy с Basic Auth:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target alloy \
      --alloy-url "https://alloy.example.com:4318" \
      --alloy-user "admin" \
      --alloy-password "secret"
    ```

18. **Экспорт в Alloy с Bearer-токеном:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target alloy \
      --alloy-url "https://alloy.example.com:4318" \
      --alloy-bearer-token "my-token"
    ```

19. **Экспорт в VictoriaLogs:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target victorialogs \
      --vl-url "http://localhost:9428"
    ```

20. **Экспорт в VictoriaLogs с Basic Auth и multi-tenancy:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target victorialogs \
      --vl-url "https://victorialogs.example.com:9428" \
      --vl-user "admin" \
      --vl-password "secret" \
      --vl-account-id "12345" \
      --vl-project-id "67890"
    ```

21. **Экспорт с настройкой размера пакета и таймаута записи:**

    ```bash
    java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
      --target clickhouse \
      --ch-url "jdbc:clickhouse://localhost:8123/default" \
      --batch-size 5000 \
      --write-timeout 120
    ```

**Форматы вывода (stdout):**

* **JSON:** Каждая запись лога выводится как отдельный JSON-объект на новой строке (NDJSON).
* **CSV:** Первая строка содержит заголовки. Поля, содержащие специальные символы, экранируются кавычками.
* **LOG:** Syslog-подобный формат, удобный для просмотра в терминале и интеграции с системами логирования.

**Коды возврата:**

* `0`: Успешное выполнение.
* `1`: Ошибка валидации (файл не найден, неверный формат).
* `2`: Непредвиденная ошибка во время выполнения.

---

### `status`

Отображает текущий статус приложения и информацию о версии.

**Синтаксис:**

```bash
status [OPTIONS]
```

**Опции:**

* `-h`, `--help`: Показать справку.

**Пример:**

```bash
java -jar onec-log-cli.jar status
```

**Вывод:**

```text
Application Status: OPERATIONAL
Version: 2.5.0
```

Версия определяется из метаданных сборки. Если версию определить не удалось, выводится `Version: DEV`.

## Устранение неполадок

### Ошибка: Global log format file (1Cv8.lgf) not found

**Причина:** Утилита не может найти файл `1Cv8.lgf`, который содержит описания метаданных (пользователи, компьютеры, события).
**Решение:** Убедитесь, что файл `1Cv8.lgf` находится в родительской директории экспортируемого `.lgp` файла (обычно это корневая директория логов кластера, а `.lgp` лежит в подпапке `rphost_*/`).

### Ошибка: Source file must have .lgp extension

**Причина:** Указан файл с расширением, отличным от `.lgp`. CLI выполняет валидацию расширения входного файла.
**Решение:** Убедитесь, что вы передаёте путь к файлу журнала с расширением `.lgp`.

### Ошибка: Source file does not exist

**Причина:** Указан неверный путь к файлу `.lgp`.
**Решение:** Проверьте путь к файлу и права доступа на чтение.

## Конфигурация

CLI поддерживает четыре способа задания параметров с приоритетом (от высшего к низшему):

1. **Аргументы командной строки** — передаются непосредственно при вызове (например, `--ch-url "..."`)
2. **Переменные окружения** — с префиксом `ONEC_LOG_`, в формате UPPER_SNAKE_CASE
3. **Файл конфигурации** — `onec-log-cli.json` в текущей директории (или путь из `ONEC_LOG_CLI_CONFIG`)
4. **Значения по умолчанию** — заданные в коде

### Переменные окружения

Имя переменной формируется из имени опции: удаляется префикс `--`, дефисы заменяются на подчёркивания, добавляется префикс `ONEC_LOG_` и переводится в верхний регистр.

| Опция CLI | Переменная окружения |
| :--- | :--- |
| `--format` | `ONEC_LOG_FORMAT` |
| `--target` | `ONEC_LOG_TARGET` |
| `--batch-size` | `ONEC_LOG_BATCH_SIZE` |
| `--ch-url` | `ONEC_LOG_CH_URL` |
| `--es-hosts` | `ONEC_LOG_ES_HOSTS` |
| `--loki-url` | `ONEC_LOG_LOKI_URL` |
| `--alloy-url` | `ONEC_LOG_ALLOY_URL` |
| `--vl-url` | `ONEC_LOG_VL_URL` |

Пример:

```bash
export ONEC_LOG_TARGET=clickhouse
export ONEC_LOG_CH_URL="jdbc:clickhouse://localhost:8123/default"
java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp
```

### Файл конфигурации

По умолчанию CLI ищет файл `onec-log-cli.json` в текущей директории. Путь к файлу можно переопределить через переменную окружения `ONEC_LOG_CLI_CONFIG`.

Файл поддерживает как kebab-case (совпадает с именами опций), так и camelCase ключи.

Пример `onec-log-cli.json`:

```json
{
  "target": "loki",
  "batch-size": 5000,
  "loki-url": "http://localhost:3100",
  "lokiTenantId": "my-tenant"
}
```

Если файл отсутствует или содержит ошибки формата, CLI продолжит работу, используя аргументы командной строки, переменные окружения и значения по умолчанию.
