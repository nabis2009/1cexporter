# Dev Environment

Автономное окружение для ручного тестирования экспорта журналов регистрации во все 7 бэкендов.
Содержит все необходимые конфигурации — достаточно скопировать папку `dev/` на любой сервер с Docker.

## Требования

- Docker Engine 24+
- Docker Compose v2
- ~3 GB свободной RAM (все бэкенды суммарно)

## Структура

```
dev/
├── compose.dev.yaml                    # Docker Compose — все сервисы
├── compose-perf.yaml                   # Отдельный стек мониторинга: Prometheus + Grafana
├── prometheus/
│   ├── prometheus.yml                  # Скрейп /actuator/prometheus приложения
│   ├── rules-onec-log.yml              # Алерты
│   ├── recording-onec-log.yml          # Recording rules
│   └── tests/                          # promtool test rules — юнит-тесты правил (гоняются в CI)
├── tls/
│   ├── Dockerfile                      # Образ для генерации сертификатов
│   ├── entrypoint.sh                   # Скрипт генерации CA + server cert
│   └── certs/                          # Сгенерированные сертификаты (gitignored)
├── tls-proxy/                          # Nginx конфиги TLS-терминации
│   ├── clickhouse.conf                 # :8443  → clickhouse:8123
│   ├── elasticsearch.conf              # :9243  → elasticsearch:9200
│   ├── opensearch.conf                 # :9244  → opensearch:9200
│   ├── loki.conf                       # :3101  → loki:3100
│   ├── alloy.conf                      # :4319  → alloy-backend:4318
│   └── victorialogs.conf               # :9429  → victorialogs:9428
├── logstash/
│   └── pipeline.conf                   # TCP input :5044 + TLS :5045 → stdout
├── loki/
│   └── loki-config.yaml                # Single-node, inmemory, no auth
├── alloy/
│   └── config.alloy                    # OTLP receiver → debug exporter
├── alloy-proxy/
│   └── default.conf                    # Nginx: ready + proxy
└── grafana/
    └── provisioning/datasources/
        └── datasources.yaml            # Loki, ClickHouse, VictoriaLogs
```

## Запуск

### 1. Генерация TLS-сертификатов (один раз)

```bash
cd dev
docker compose -f compose.dev.yaml --profile=setup up tls
```

При развёртывании на удалённом сервере передайте IP через `EXTRA_SAN_IP`:

```bash
docker compose -f compose.dev.yaml --profile=setup run -e EXTRA_SAN_IP=192.168.10.124 tls
```

Создаёт в `tls/certs/`:

| Файл | Назначение |
|---|---|
| `ca.crt`, `ca.key` | Корневой CA (self-signed) |
| `server.crt`, `server.key` | Серверный сертификат с SAN на все сервисы |
| `server-pkcs8.key` | Тот же ключ в PKCS#8 — требуется Logstash TCP input |
| `server-chain.crt` | Полная цепочка (server + CA) |
| `truststore.p12` | Java truststore с CA (пароль: `changeit`) |

SAN включает: `clickhouse`, `elasticsearch`, `opensearch`, `logstash`, `loki`, `alloy`, `victorialogs`, `tls-proxy`, `localhost`, `127.0.0.1`, `::1` + опционально IP из `EXTRA_SAN_IP`.

При повторном запуске существующие сертификаты не перезаписываются. Для перегенерации удалите `tls/certs/*`.

### 2. Запуск всех сервисов

```bash
docker compose -f compose.dev.yaml up -d
```

### 3. Проверка

```bash
# Все контейнеры должны быть healthy/running
docker compose -f compose.dev.yaml ps

# Проверка HTTP (plain)
curl -s http://localhost:9200/_cluster/health | jq .

# Проверка HTTPS (TLS)
curl -s --cacert tls/certs/ca.crt https://localhost:9243/_cluster/health | jq .
```

### 4. Остановка

```bash
docker compose -f compose.dev.yaml down

# С удалением данных
docker compose -f compose.dev.yaml down -v
```

## Порты

### HTTP (plain) — для отладки и прямого доступа

| Сервис | Порт | Описание |
|---|---|---|
| ClickHouse | 8123 | HTTP API |
| ClickHouse | 9000 | Native protocol |
| Elasticsearch | 9200 | REST API |
| OpenSearch | 9201 | REST API (9201 чтобы не конфликтовать с ES) |
| Logstash | 5044 | TCP input, codec `json_lines` (прямое подключение) |
| Loki | 3100 | Push/Query API |
| Alloy | 4318 | OTLP HTTP (через nginx proxy) |
| VictoriaLogs | 9428 | JSON Lines API |
| Grafana | 3000 | Web UI (admin/admin) |

### HTTPS (TLS) — для тестирования SSL-соединений

| Сервис | Порт | Описание |
|---|---|---|
| ClickHouse | 8443 | HTTPS → clickhouse:8123 |
| Elasticsearch | 9243 | HTTPS → elasticsearch:9200 |
| OpenSearch | 9244 | HTTPS → opensearch:9200 |
| Logstash | 5045 | TCP over TLS (терминируется самим Logstash, не `tls-proxy`) |
| Loki | 3101 | HTTPS → loki:3100 |
| Alloy | 4319 | HTTPS → alloy-backend:4318 |
| VictoriaLogs | 9429 | HTTPS → victorialogs:9428 |

TLS-терминация для HTTP-бэкендов выполняется единым nginx-контейнером `tls-proxy`.
Исключение — Logstash: его протокол это сырой TCP, который nginx в HTTP-контексте проксировать
не может, поэтому TLS терминирует сам Logstash (`ssl_enabled` в `logstash/pipeline.conf`).

## Подключение приложения

### Вариант A: с truststore (проверка сертификата)

Запуск из IDE с JVM-параметрами (для ClickHouse JDBC):

```
-Djavax.net.ssl.trustStore=/path/to/dev/tls/certs/truststore.p12
-Djavax.net.ssl.trustStorePassword=changeit
```

Пример конфигурации storage через REST API с указанием truststore:

```json
{
  "type": "clickhouse",
  "name": "dev-ch-ssl",
  "url": "jdbc:ch:https://localhost:8443",
  "username": "default",
  "password": "dev",
  "sslEnabled": true,
  "truststorePath": "/path/to/dev/tls/certs/truststore.p12",
  "truststorePassword": "changeit"
}
```

> **Пароль truststore:** `changeit` — стандартный пароль, назначается при генерации в `tls/entrypoint.sh`.
> Поле `truststorePassword` используется при тесте подключения (HTTP). Для ClickHouse JDBC-соединения
> truststore передаётся через JVM-параметры `javax.net.ssl.trustStore*`.

### Вариант B: без проверки сертификата (insecure)

```json
{
  "type": "elasticsearch",
  "name": "dev-es",
  "url": "https://localhost:9243",
  "sslEnabled": true,
  "sslInsecure": true
}
```

### Примеры для каждого бэкенда

```json
// ClickHouse (HTTPS)
{
  "type": "clickhouse",
  "name": "dev-ch",
  "url": "jdbc:ch:https://localhost:8443/default",
  "username": "default",
  "password": "dev"
}

// Elasticsearch (HTTPS)
{
  "type": "elasticsearch",
  "name": "dev-es",
  "url": "https://localhost:9243",
  "sslEnabled": true,
  "sslInsecure": true
}

// OpenSearch (HTTPS)
{
  "type": "opensearch",
  "name": "dev-os",
  "url": "https://localhost:9244",
  "sslEnabled": true,
  "sslInsecure": true
}

// Logstash (TCP over TLS) — url в формате host:port, без схемы
{
  "type": "logstash",
  "name": "dev-ls",
  "url": "localhost:5045",
  "sslEnabled": true,
  "sslInsecure": true
}

// Loki (HTTPS) — compression: gzip (default)
{
  "type": "loki",
  "name": "dev-loki",
  "url": "https://localhost:3101",
  "sslEnabled": true,
  "sslInsecure": true
}

// Alloy (HTTPS)
{
  "type": "alloy",
  "name": "dev-alloy",
  "url": "https://localhost:4319",
  "sslEnabled": true,
  "sslInsecure": true,
  "gzipEnabled": true
}

// VictoriaLogs (HTTPS)
{
  "type": "victorialogs",
  "name": "dev-vl",
  "url": "https://localhost:9429",
  "sslEnabled": true,
  "sslInsecure": true,
  "gzipEnabled": true
}
```

## Grafana

Доступна по адресу http://localhost:3000 (admin/admin).

Образ собирается с предустановленными плагинами (`grafana-clickhouse-datasource`, `victoriametrics-logs-datasource`).

Автоматически настроены datasources:

- **Loki** — запросы по журналам в Loki
- **ClickHouse** — запросы к таблицам событий
- **VictoriaLogs** — запросы LogsQL

## Perf-стек: Prometheus + Grafana

Отдельный от `compose.dev.yaml` стек (`compose-perf.yaml`) — снимает метрики с уже запущенного
приложения и рисует их в Grafana. Бэкенды экспорта ему не нужны.

### 1. Создать файл с паролем скрейпа (один раз)

`/actuator/prometheus` закрыт ролью ADMIN, поэтому Prometheus ходит туда с basic auth.
Пароль читается из файла — переменные окружения в конфиге Prometheus не раскрываются:

```bash
printf 'admin' > dev/prometheus/scrape_password
```

Логин зашит как `admin` (`prometheus/prometheus.yml`), в файл кладётся пароль этого
пользователя из `users.json` приложения. Файл в `.gitignore`.

### 2. Запуск

```bash
docker compose -f dev/compose-perf.yaml up -d
```

Приложение при этом должно быть запущено на хосте, на порту `8080`. Prometheus видит его как
`host.docker.internal:8080` — адрес задан литералом в `prometheus/prometheus.yml`, потому что
Prometheus не раскрывает `${VAR}`; другой хост или порт правится прямо в этом файле.

### 3. Проверка

```bash
# Таргет 1cexporter должен быть UP
open http://localhost:9090/targets

# Grafana с преднастроенным Prometheus
open http://localhost:3000
```

Адрес Prometheus для Grafana берётся из `PROMETHEUS_URL` (см. `.env.example`) — эту переменную
подставляет docker compose, поэтому её можно переопределить в `dev/.env`.

### 4. Проверка правил Prometheus перед пушем

Правила и recording rules проверяются в CI джобой `lint-prometheus-rules` (стадия `.pre`):
`promtool check rules`, `promtool test rules` на `prometheus/tests/*_test.yml` и канарейка,
которая роняет джобу, если тесты перестали ловить семантически мёртвое правило. Локально —
тот же образ, что и в CI (тег совпадает с `compose-perf.yaml`):

```bash
cd dev/prometheus
docker run --rm -v "$PWD:/rules" -w /rules --entrypoint /bin/promtool prom/prometheus:v3.5.0 \
  check rules rules-onec-log.yml recording-onec-log.yml
docker run --rm -v "$PWD:/rules" -w /rules --entrypoint /bin/promtool prom/prometheus:v3.5.0 \
  test rules tests/*_test.yml
```

Тесты — не про синтаксис, а про срабатывание: правило, у которого стороны `and` или `/` несут
разные наборы меток, синтаксически безупречно и при этом никогда не срабатывает. Новый алерт
или смена тегов метрики — повод добавить кейс в `tests/`; `promtool` сравнивает значения
`exp_samples` точно, поэтому подбирайте входные ряды с представимым результатом (см. комментарии
в `tests/recording_test.yml`).

> **Чего эти тесты не ловят.** Входные ряды написаны руками по чтению Java-кода метрик, то есть
> правила согласованы с тестами, а не с приложением. Коммит, меняющий теги в Java, эту джобу даже
> не запустит (`rules: changes: dev/prometheus/**`), а если запустит — она останется зелёной.
> Дрейф со стороны Java ловят контрактные тесты: они ассертят по тексту экспозиции настоящего
> `PrometheusMeterRegistry` и падают в обычном прогоне тестов.
>
> - `ExportMetricsPrometheusContractTest` в `onec-log-exporter` — метрики, чьи наборы меток
>   читают выражения здесь, метры circuit breaker, которые читает `OnecLogCircuitBreakerRejecting`
>   (#115), и счётчики потери `onec_log_events_lost_total` и `onec_log_events_rejected_total`, которые
>   читают `OnecLogEventsLost` и `OnecLogEventsRejected` (#131). Три алерт-метрики
>   (`events_spilled_total`, `metrics_tracked_exporters`, `spill_buffer_full_total`) вне его —
>   issue #70.
> - `ManagerMetricsPrometheusContractTest` в `onec-log-manager` — гейдж отказов
>   `onec_log_manager_exporters_failing`, который читает `OnecLogExportersFailing`.
> - `MicrometerParserMetricsPrometheusContractTest` в `onec-log-spring-boot-starter` — счётчик
>   `onec_log_parser_data_dropped_characters_total`, который читает `OnecLogParserDataDropped`, и
>   то, что ряд появляется только при первом сбросе.
> - `MicrometerConverterMetricsPrometheusContractTest` в `onec-log-spring-boot-starter` — счётчики
>   `onec_log_converter_failures_total` и `onec_log_converter_poison_skipped_total`, которые читают
>   `OnecLogConverterFailures` и `OnecLogConverterPoisonSkipped` (#136), и то, что оба ряда есть нулём
>   до первой потери — вместе с прочими метрами файла.
>
> Тот же список — в заголовке `rules-onec-log.yml`. Новый алерт по-прежнему повод добавить кейс в
> `tests/`, а смена набора меток — повод поправить обе стороны.

## Сценарии тестирования

| Сценарий | Как проверить |
|---|---|
| Экспорт через HTTP | Подключить storage с `http://localhost:<plain-port>` |
| Экспорт через HTTPS | Подключить storage с `https://localhost:<tls-port>`, `sslInsecure: true` |
| Экспорт с truststore | JVM-параметр `-Djavax.net.ssl.trustStore=...`, `sslInsecure: false` |
| Отказ бэкенда | `docker compose -f compose.dev.yaml stop elasticsearch` → CircuitBreaker → DiskSpill |
| Восстановление | `docker compose -f compose.dev.yaml start elasticsearch` → SpillReplay |
| Ротация логов | Добавить новый .lgp файл в директорию логов |
| Cursor recovery | Остановить приложение → запустить → проверить продолжение с нужной позиции |

## Troubleshooting

**tls-proxy не запускается:**
Убедитесь что сертификаты сгенерированы (`tls/certs/server.crt` существует). Запустите шаг 1.

**Порт занят:**
Остановите конфликтующий сервис или измените маппинг портов в `compose.dev.yaml`.

**Elasticsearch/OpenSearch не стартует (vm.max_map_count):**
```bash
sudo sysctl -w vm.max_map_count=262144
```

**413 Request Entity Too Large (nginx proxy):**
Nginx-прокси `tls-proxy` и `alloy-proxy` имеют лимит `client_max_body_size 50m`. При экспорте очень больших батчей уменьшите `--batch-size` (например, `500`). К Logstash не относится — там сырой TCP без прокси.

**Logstash: `Address already in use` на 5044:**
Образ Logstash содержит собственный `pipeline/logstash.conf` с beats input на 5044.
Поэтому `logstash/pipeline.conf` монтируется **поверх** него (`.../pipeline/logstash.conf`),
а не как второй файл — иначе поднимаются оба input-а и порт конфликтует.

**Logstash TLS: `(certificate_required) Empty client certificate chain`:**
В Logstash 9.x tcp input по умолчанию требует клиентский сертификат. Экспортёр mTLS не использует,
поэтому в `logstash/pipeline.conf` задано `ssl_client_authentication => "none"`.

**Logstash TLS: ключ не читается:**
tcp input требует ключ в формате PKCS#8. Используется `tls/certs/server-pkcs8.key`,
который генерируется шагом 1 (`openssl pkcs8 -topk8 -nocrypt`), а не `server.key`.

**429 Rate Limited (Loki):**
Loki dev-конфигурация настроена с увеличенными rate limits (`ingestion_rate_mb: 64`). Если при больших батчах возникает 429, уменьшите `--batch-size`.

**ClickHouse HTTPS — hostname verification:**
ClickHouse JDBC 0.9.x использует Apache HttpClient, который не поддерживает `--insecure`. Для HTTPS-подключения к ClickHouse требуется сертификат с IP сервера в SAN и truststore:
```
java -Djavax.net.ssl.trustStore=tls/certs/truststore.p12 \
     -Djavax.net.ssl.trustStorePassword=changeit \
     -jar onec-log-cli.jar export -t clickhouse \
     --ch-url "jdbc:ch:https://localhost:8443/default?user=default&password=dev" ...
```

**Grafana не показывает данные из ClickHouse/VictoriaLogs:**
Установите плагины: Grafana UI → Administration → Plugins → поиск по имени → Install.
