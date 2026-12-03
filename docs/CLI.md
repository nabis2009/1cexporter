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
* `--write-timeout`: Таймаут записи одного пакета в хранилище (в секундах), включая установку соединения и ретраи. По истечении таймаута запись активно отменяется; статус доставки последнего пакета в бэкенде остаётся неизвестным (at-least-once).
  * Значение по умолчанию: `60`.
* `--shutdown-timeout`: Бюджет на корректное завершение (graceful shutdown) при `Ctrl+C` (`SIGINT`) или `SIGTERM` (в секундах). За это время команда пытается завершить текущую запись или сбросить накопленный буфер и закрыть хранилище.
  * Значение по умолчанию: `10`.

**Опции ClickHouse:**

* `--ch-url`: URL подключения к ClickHouse. HTTP: `jdbc:clickhouse://localhost:8123/default`, HTTPS: `jdbc:ch:https://localhost:8443/default`. Также поддерживается `jdbc:ch://` (HTTP).
* `--ch-truststore`: Путь к файлу truststore для SSL-подключения к ClickHouse. JKS и PKCS12 передаются
  драйверу как `trust_store`, файлы `.pem`/`.crt`/`.cer` — как `sslrootcert`.
* `--ch-truststore-password`: Пароль для truststore ClickHouse.

**Опции Elasticsearch:**

* `--es-hosts`: Список хостов Elasticsearch через запятую (например, `http://localhost:9200`).
* `--es-index`: Имя индекса в Elasticsearch.
* `--es-user`: Имя пользователя (для Basic Auth).
* `--es-password`: Пароль (для Basic Auth).
* `--es-apikey`: API Key (альтернатива Basic Auth).
* `--es-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--es-truststore`: Путь к файлу truststore для SSL-подключения к Elasticsearch (JKS, PKCS12 или PEM).
* `--es-truststore-password`: Пароль для truststore Elasticsearch (для JKS по умолчанию `changeit`, для PKCS12 — пустой, для PEM игнорируется).
* `--es-deterministic-ids`: Использовать детерминированный `_id` документа (`<fileName>_<endPosition>`) для exactly-once dedup на retry. По умолчанию `false` — Elasticsearch автогенерирует `_id`, что даёт ~10–20% выше throughput. Включать только когда строго требуется exactly-once.
* `--es-refresh-interval`: `index.refresh_interval` для index template (применяется только к новым индексам). Формат — единицы времени ES (`30s`, `1m`) или `-1`. По умолчанию `30s`.

**Опции OpenSearch:**

* `--os-hosts`: Список хостов OpenSearch через запятую (например, `https://localhost:9200`).
* `--os-index`: Имя индекса в OpenSearch.
* `--os-user`: Имя пользователя (для Basic Auth).
* `--os-password`: Пароль (для Basic Auth).
* `--os-apikey`: API Key (формат: `id:key` или только `key`).
* `--os-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--os-truststore`: Путь к файлу truststore для SSL-подключения к OpenSearch (JKS, PKCS12 или PEM).
* `--os-truststore-password`: Пароль для truststore OpenSearch.
* `--os-deterministic-ids`: Использовать детерминированный `_id` документа (`<fileName>_<endPosition>`) для exactly-once dedup на retry. По умолчанию `false` — OpenSearch автогенерирует `_id`, что даёт ~10–20% выше throughput. Включать только когда строго требуется exactly-once.
* `--os-refresh-interval`: `index.refresh_interval` для index template (применяется только к новым индексам). Формат — единицы времени OS (`30s`, `1m`) или `-1`. По умолчанию `30s`.

**Опции Logstash:**

* `--ls-hosts`: Список хостов Logstash **TCP Input** через запятую в формате `host:port` (например, `localhost:5044`, для TLS с системным truststore — `ssl://localhost:5044`). Порт по умолчанию — `5044`.
* `--ls-index`: Префикс имени индекса для Logstash (передаётся в поле `@metadata.index`).
* `--ls-insecure`: Отключить проверку SSL-сертификата (небезопасно, только для разработки).
* `--ls-truststore`: Путь к файлу truststore для TLS-подключения к Logstash (JKS, PKCS12 или PEM). Указание этой опции включает TLS автоматически, даже без префикса `ssl://` в `--ls-hosts`.
* `--ls-truststore-password`: Пароль для truststore Logstash.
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
* `--loki-truststore`: Путь к файлу truststore для HTTPS-подключения к Loki (JKS, PKCS12 или PEM).
* `--loki-truststore-password`: Пароль для truststore Loki.
* `--loki-cursor-file`: Путь к файлу курсора (по умолчанию: `.loki-cursor` в текущей директории).
* `--loki-protobuf`: Использовать формат Protobuf + Snappy вместо JSON + GZIP для Loki Push API.

**Опции Alloy:**

* `--alloy-url`: URL Alloy OTLP HTTP endpoint (например, `http://localhost:4318`).
* `--alloy-user`: Имя пользователя (для HTTP Basic Auth).
* `--alloy-password`: Пароль (для HTTP Basic Auth).
* `--alloy-bearer-token`: Bearer-токен.
* `--alloy-insecure`: Отключить проверку SSL-сертификата.
* `--alloy-truststore`: Путь к файлу truststore для HTTPS-подключения к Alloy (JKS, PKCS12 или PEM).
* `--alloy-truststore-password`: Пароль для truststore Alloy.
* `--alloy-cursor-file`: Путь к файлу курсора (по умолчанию: `.alloy-cursor` в текущей директории).

**Опции VictoriaLogs:**

* `--vl-url`: URL VictoriaLogs (например, `http://localhost:9428`).
* `--vl-user`: Имя пользователя (для HTTP Basic Auth).
* `--vl-password`: Пароль (для HTTP Basic Auth).
* `--vl-bearer-token`: Bearer-токен.
* `--vl-account-id`: Account ID для multi-tenancy.
* `--vl-project-id`: Project ID для multi-tenancy.
* `--vl-insecure`: Отключить проверку SSL-сертификата.
* `--vl-truststore`: Путь к файлу truststore для HTTPS-подключения к VictoriaLogs (JKS, PKCS12 или PEM).
* `--vl-truststore-password`: Пароль для truststore VictoriaLogs.
* `--vl-cursor-file`: Путь к файлу курсора (по умолчанию: `.victorialogs-cursor` в текущей директории).
* `--vl-gzip`: GZIP-сжатие для VictoriaLogs. Значение по умолчанию: `true`; отключается явным значением — `--vl-gzip=false` (или `--vl-gzip false`).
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

5. **Экспорт с корпоративным CA (truststore):**

   Все семь сетевых бэкендов принимают truststore в форматах **PEM** (`.pem`/`.crt`/`.cer`), **PKCS12** (`.p12`/`.pfx`) и **JKS** (`.jks`) через выделенные опции `--<prefix>-truststore` и `--<prefix>-truststore-password` (`ch`, `es`, `os`, `ls`, `loki`, `alloy`, `vl`). Для пароля предпочтительно использовать переменную окружения `ONEC_LOG_<PREFIX>_TRUSTSTORE_PASSWORD`.

   ClickHouse (HTTPS + PKCS12):

   ```bash
   export ONEC_LOG_CH_TRUSTSTORE_PASSWORD='changeit'
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target clickhouse \
     --ch-url "jdbc:ch:https://clickhouse-server:8443/default?user=default&password=secret" \
     --ch-truststore /path/to/truststore.p12
   ```

   Elasticsearch / Loki / Logstash с PEM-сертификатом корпоративного CA:

   ```bash
   java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp \
     --target elasticsearch \
     --es-hosts "https://es.corp.local:9200" \
     --es-index "onec-logs" \
     --es-truststore /etc/ssl/certs/corp-ca.pem
   ```

   Для Logstash достаточно указать `--ls-truststore` — TLS включится автоматически без префикса `ssl://`.
   Если `--<prefix>-insecure` указан одновременно с `--<prefix>-truststore`, приоритет имеет `--<prefix>-insecure` (проверка сертификатов отключается).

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
* `1`: Ошибка валидации или экспорта (файл не найден, неверный формат, ошибка/таймаут хранилища).
* `2`: Ошибка разбора аргументов picocli или непредвиденная ошибка при выводе в stdout.
* `130`: Экспорт прерван сигналом `Ctrl+C` (`SIGINT`) / `SIGTERM`.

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

## Коды выхода

| Код | Когда |
| :--- | :--- |
| `0` | экспорт закончен |
| `1` | ошибка в окружении команды: аргументы или секреты не прошли проверку команды; нет `.lgp` или `1Cv8.lgf`; журнал не читается (`LogParseException` — переросший узел, сбой ввода-вывода); с 2.9 — сбой разрешения ссылок события по `1Cv8.lgf` (`ReferenceResolutionException`, #147); хранилище недоступно, не приняло запись или не ответило за `--write-timeout`. При записи в хранилище — и любая другая ошибка экспорта, в том числе таймаут разрешения ссылок: `Export to storage failed` |
| `2` | picocli не разобрал аргументы (нет обязательного параметра, неизвестное значение опции); при выводе в stdout — непредвиденная ошибка, `An unexpected error occurred` со стектрейсом в stderr, в том числе таймаут разрешения ссылок |
| `130` | экспорт прерван по `Ctrl+C` (`SIGINT`) / `SIGTERM`; накопленный буфер сбрасывается и ресурсы закрываются в пределах `--shutdown-timeout`, при исчерпании бюджета в stderr печатается явное предупреждение |

### Завершение по `Ctrl+C` (`SIGINT`) и `SIGTERM`

При получении `SIGINT` / `SIGTERM` CLI останавливает чтение новых событий и выделяет бюджет `--shutdown-timeout` (по умолчанию `10` секунд):

* **Вывод в `stdout`:** буфер `stdout` сбрасывается без примеси логов, ридеры закрываются, сообщение о прерывании выводится в `stderr`.
* **Вывод в хранилище:** если есть уже отправленный в бэкенд пакет (in-flight), команда даёт ему доехать в пределах оставшегося бюджета; если накоплен неполный буфер (меньше `--batch-size`), он отправляется до закрытия; затем закрывается writer (соединения и файл курсора).
* **Исчерпание бюджета:** если запись или закрытие не укладываются в `--shutdown-timeout`, текущая запись активно отменяется (`cancel(true)` + прерывание потока), в `stderr` печатается явное сообщение о незавершённой доставке/закрытии, и процесс завершается. Статус отменённого in-flight пакета в бэкенде неизвестен (семантика at-least-once — при повторном запуске возможны дубли).
* **Повторный `Ctrl+C`:** стандартная JVM в процессе выполнения shutdown-хуков не перехватывает повторный `SIGINT` публичным API, поэтому защита от зависания обеспечивается коротким бюджетом `--shutdown-timeout`. Для немедленной остановки без ожидания используйте `SIGKILL` (`kill -9`).

Событие, которое не удалось сконвертировать само по себе — битая дата, узел короче 17 полей, — экспорт
не обрывает: оно пропускается с WARN, а команда продолжает.

## Устранение неполадок

### Ошибка: Resolving the references of the event … broke

**Причина:** Не прочитался `1Cv8.lgf`, когда разрешались ссылки события — пользователь, компьютер,
метаданные: файла нет, он не читается, его хвост — незакрытая запись больше лимита буфера. До 2.9
событие в таком случае пропускалось, а команда продолжала; теперь экспорт обрывается с кодом 1, ERROR
`Error parsing log file: …` со стектрейсом (#147).
**Решение:** По причине в стектрейсе — как в разделе «Сбой чтения `1Cv8.lgf`» в
[RUNBOOKS.md](RUNBOOKS.md#сбой-чтения-1cv8lgf). Ссылка, которой в `1Cv8.lgf` просто нет, ошибкой не
считается: событие выгружается с пустым значением этой ссылки и WARN `Reference <тип> <номер> is not in …`.

### Ошибка: Global log format file (1Cv8.lgf) not found

**Причина:** Утилита не может найти файл `1Cv8.lgf`, который содержит описания метаданных (пользователи, компьютеры, события).
**Решение:** Убедитесь, что файл `1Cv8.lgf` находится в родительской директории экспортируемого `.lgp` файла (обычно это корневая директория логов кластера, а `.lgp` лежит в подпапке `rphost_*/`).

### Ошибка: Source file must have .lgp extension

**Причина:** Указан файл с расширением, отличным от `.lgp`. CLI выполняет валидацию расширения входного файла.
**Решение:** Убедитесь, что вы передаёте путь к файлу журнала с расширением `.lgp`.

### Ошибка: Source file does not exist

**Причина:** Указан неверный путь к файлу `.lgp`.
**Решение:** Проверьте путь к файлу и права доступа на чтение.

### Ошибка: хранилище недоступно

**Причина:** Хранилище не отвечает. С 2.9 (#122) CLI не ждёт его минутами: подключение — одна попытка,
один проход по узлам. Неудачную попытку записи — подключение или отправку — Loki, Alloy, VictoriaLogs,
Elasticsearch, OpenSearch и Logstash повторяют 2 раза с паузами; на закрытом порту это 1,5–3 с. ClickHouse
подключается уже при создании хранилища и запись не повторяет: на закрытом порту команда завершается ошибкой
сразу. Число повторов и паузы в CLI не настраиваются: он берёт умолчания библиотеки (у сервера повторов 3).
Спилла у CLI нет, поэтому после этого команда завершается ошибкой.
**Решение:** Проверьте адрес и доступность хранилища и запустите экспорт снова.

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
| `--es-password` | `ONEC_LOG_ES_PASSWORD` |
| `--loki-bearer-token` | `ONEC_LOG_LOKI_BEARER_TOKEN` |

Правило действует для **любой** опции, включая секретные, за одним исключением: служебные
`--help` и `--version` из маппинга исключены. Иначе `ONEC_LOG_VERSION` — переменная, которую
легко встретить в CI под совсем другим смыслом — стала бы значением флага `--version`, а
значение вида `2.9.0` не булево и было бы отвергнуто на разборе, не дав запустить команду.
По той же причине эти две опции не читаются и из `onec-log-cli.json`.

### Секреты: не передавайте их аргументами

Аргументы командной строки видны всем в системе (`ps aux`, `/proc/<pid>/cmdline`) и оседают в истории
оболочки. Для паролей и токенов используйте переменные окружения — это рекомендованный способ:

```bash
export ONEC_LOG_ES_PASSWORD='s3cret'
java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp --target elasticsearch --es-hosts http://es:9200
```

С 2.9 секретные опции (`--ch-truststore-password`, `--es-password`, `--es-apikey`, `--es-truststore-password`,
`--os-password`, `--os-apikey`, `--os-truststore-password`, `--ls-truststore-password`, `--loki-password`,
`--loki-bearer-token`, `--loki-truststore-password`, `--alloy-password`, `--alloy-bearer-token`,
`--alloy-truststore-password`, `--vl-password`, `--vl-bearer-token`, `--vl-truststore-password`) объявлены
как `interactive` с `arity = "0..1"`. Отсюда три режима:

| Как указано | Что происходит |
| :--- | :--- |
| опция не указана | значение берётся из `ONEC_LOG_*`, затем из файла конфигурации — **основной режим для CI и cron** |
| `--es-password s3cret` | значение берётся из аргумента (работает как раньше, но виден в `ps`) |
| `--es-password` без значения | запрос ввода с терминала; без терминала (CI, cron, `< /dev/null`) команда завершается с ошибкой |

> **Порядок аргументов.** Из-за `arity = "0..1"` опция съедает следующий токен, поэтому
> `export --es-password /var/1c/logs/x.lgp` положит **путь в пароль**; команда завершится с
> `Missing required parameter: '<sourcePath>'` (код 2), молча она не отработает. Указывайте значение
> через знак равенства (`--es-password=s3cret`) либо ставьте секретные опции после позиционного
> аргумента.

> **Пустое значение не принимается.** Если терминала нет, picocli читает конец потока и подставляет
> пустую строку. Раньше такой запуск уходил в бэкенд с пустым паролем и падал там на 401; теперь он
> отвергается сразу, с указанием переменной окружения. То же самое произойдёт, если на реальном
> приглашении нажать Enter, не введя ничего. Проверка сделана по пустому значению, а не по наличию
> терминала, специально: `echo 's3cret' | onec-log-cli export … --es-password` — рабочий способ
> передать секрет, не показывая его в `ps`.

> **Приглашение ввода печатается в stdout.** Это поведение picocli, переопределить поток нельзя
> (`CommandLine#setOut` на него не влияет). Поэтому комбинация секретной опции с `--target stdout`
> запрещена: иначе приглашение оказалось бы первой строкой JSON-потока. Экспорту в stdout креденшелы
> не нужны, так что запрет ничего не отнимает. В скриптах всё равно используйте переменные окружения.
>
> Точнее: запрет убирает **соседство** приглашения с данными, а не саму печать. Приглашение picocli
> выводит на этапе разбора аргументов, то есть раньше, чем срабатывает проверка, поэтому для
> `export … --target stdout --es-password` в stdout уходит строка `Enter value for --es-password: `,
> после чего команда завершается с кодом 1 и данных не печатает. Замер:
>
> ```
> $ onec-log-cli export t.lgp --target stdout --format json --es-password < /dev/null
> stdout: "Enter value for --es-password (ElasticSearch password): "   # и больше ничего
> stderr: Error: --es-password cannot be combined with --target stdout. …
> rc:     1
> ```
>
> То есть конвейер `… | jq` на этом пути получит невалидный ввод и упадёт — но упадёт на пустом
> результате, а не на подмешанной в данные строке. Байт-чистым stdout остаётся на всех путях, где
> данные вообще печатаются.

Пример:

```bash
export ONEC_LOG_TARGET=clickhouse
export ONEC_LOG_CH_URL="jdbc:clickhouse://localhost:8123/default"
java -jar onec-log-cli.jar export /var/1c/logs/20231025000000.lgp
```

### Потоки вывода

С 2.9 **stdout содержит только данные**, все логи идут в stderr. Это делает вывод машиночитаемым:

```bash
java -jar onec-log-cli.jar export /var/1c/logs/x.lgp --format=json | jq -e .
```

До 2.9 в stdout попадали баннер Spring, строки старта контекста и прикладные логи, поэтому первая же
строка, которую получал `jq`, не была JSON.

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
