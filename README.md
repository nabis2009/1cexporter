# 1cexporter

![Build Status](https://img.shields.io/badge/build-passing-brightgreen)
![Java](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.0-green)
![License](https://img.shields.io/badge/license-MIT-blue)

**1cexporter** — это решение для экспорта журналов регистрации событий 1С:Предприятие в современные аналитические системы (ClickHouse, Elasticsearch, OpenSearch, Logstash, Grafana Loki, Grafana Alloy, VictoriaLogs) и локальные файлы. Решение основано на https://github.com/akpaevj/OneSTools.EventLog.

Проект разработан для обеспечения надежной доставки событий в реальном времени, disk spill buffer для graceful degradation, гибкую конфигурацию и высокую скорость обработки данных.

> **Этот репозиторий на GitHub — read-only витрина.** Разработка ведётся во внутреннем GitLab,
> сюда публикуется снимок кода каждого выпуска и готовые бинарники — во вкладке Releases.
> Issues и Pull Requests отключены — принять их технически невозможно, любой коммит здесь
> будет перезаписан следующей публикацией. Как связаться — см. [CONTRIBUTING.md](CONTRIBUTING.md).
>
> История коммитов сюда не переносится: каждый выпуск — отдельный коммит-снимок,
> поэтому теги на GitHub указывают на снимки, а не на исходные коммиты GitLab.

## 📦 Releases

Готовые артефакты каждого выпуска — во вкладке **Releases** (<https://github.com/nabis2009/1cexporter/releases>):

| Артефакт | Назначение |
|---|---|
| `onec-log-server-<version>.jar` | Серверное приложение (Web UI + REST API) |
| `onec-log-cli-<version>.jar` | CLI для разового экспорта |
| `onec-log-cli-<version>-linux-amd64`, `onec-log-cli-<version>-windows-amd64.exe` | Native-бинарники CLI, JVM не требуется |
| `1cexporter-server-<version>-amd64.deb`, `...-x86_64.rpm`, `...-amd64.msi` | Инсталляторы со встроенным JRE |
| `SHA256SUMS`, `SHA256SUMS.sig` | Контрольные суммы и подпись |

Состав конкретного выпуска перечислен в его описании — Windows-артефакты собираются
не всегда, и их отсутствие видно в списке.

Проверка целостности и подлинности:

```bash
sha256sum -c SHA256SUMS

# Подпись сделана cosign; публичный ключ cosign.pub лежит в корне репозитория
cosign verify-blob --key cosign.pub --signature SHA256SUMS.sig \
  --insecure-ignore-tlog=true SHA256SUMS
```

## 🚀 Быстрый старт

### Вариант 1. Готовый образ из Docker Hub (рекомендуется)

Ничего собирать не нужно — образ [`nabi911/onec-log-server`](https://hub.docker.com/r/nabi911/onec-log-server) уже опубликован.

```bash
# Linux: выдать каталог пользователю контейнера (uid 1001) — один раз.
# На Docker Desktop (macOS/Windows) шаг не нужен.
mkdir -p config && sudo chown 1001:1001 config

docker compose -f compose.hub.yaml up -d
```

Через ~20 секунд UI доступен на <http://localhost:8080>, логин `admin` / `admin` — **смените пароль после первого входа**.

Файл `compose.hub.yaml` лежит в корне проекта. Флаг `-f` обязателен: автоматически подхватывается только `compose.override.yaml`.

Проверка:

```bash
docker compose -f compose.hub.yaml ps      # ожидаем статус (healthy)
curl -sf http://localhost:8080/actuator/health
```

### Вариант 2. Сборка из исходников

Нужна при разработке или когда требуется собственная сборка. Занимает несколько минут (Maven собирает все модули внутри контейнера):

```bash
docker compose up -d
```

Минимальный `compose.yaml` (уже есть в корне проекта):

```yaml
services:
  1cexporter:
    build: .
    ports:
      - "8080:8080"
```

Для production добавьте volumes и переменные окружения:

```yaml
services:
  1cexporter:
    build: .
    ports:
      - "8080:8080"
    volumes:
      - /path/to/1c/logs:/logs:ro
      - ./config:/config
    environment:
      ONEC_LOG_ENABLED: "true"
      ONEC_LOG_PORTION: 5000
      ONEC_LOG_CLICKHOUSE_ENABLED: "true"
      ONEC_LOG_CLICKHOUSE_URL: jdbc:clickhouse://clickhouse:8123/default
```

👉 **[Подробнее о Docker](docs/DOCKER.md)** — теги, отличия Hub-образа от локальной сборки, тюнинг JVM.

## 📑 Содержание

- [1cexporter](#1cexporter)
  - [🚀 Быстрый старт](#-быстрый-старт)
  - [📑 Содержание](#-содержание)
  - [🧪 Dev Environment](#-dev-environment)
  - [🐳 Docker](#-docker)
  - [📋 Требования](#-требования)
  - [🛠 Установка](#-установка)
    - [Сборка из исходного кода](#сборка-из-исходного-кода)
  - [⚙️ Конфигурация](#️-конфигурация)
  - [📊 Мониторинг и Метрики](#-мониторинг-и-метрики)
  - [💻 Использование CLI](#-использование-cli)
  - [🏗 Архитектура](#-архитектура)
  - [🤝 Контрибьютинг](#-контрибьютинг)
  - [📄 Лицензия](#-лицензия)

## 🐳 Docker

Проект предоставляет несколько Docker-образов:

| Образ | Dockerfile | Назначение |
|---|---|---|
| **Docker Hub** `nabi911/onec-log-server` | генерируется в CI (stage `build-image`) | Готовый серверный образ, публикуется в Harbor и автоматически реплицируется в Docker Hub вместе с cosign-подписями. Теги: `latest`, `beta`/`develop`, `<version>` (напр. `2.8.0`). Только `linux/amd64` |
| JVM server | `Dockerfile` | Основной серверный образ (`eclipse-temurin:25-jre`) |
| Native CLI | `Dockerfile.native-linux` | Нативный CLI-бинарник (`distroless/base-debian12:nonroot`) |
| CI Release | `Dockerfile.ci-release` | CI-образ для сборки и релиза |
| CI Docker | `Dockerfile.ci-docker` | Docker-in-Docker + cosign для CI |
| GraalVM base | `Dockerfile.graalvm-base` | Базовый образ native-image с предустановленным `findutils` для CI |

👉 **[Подробная документация по Docker](docs/DOCKER.md)** — build args, volumes, healthcheck, примеры конфигурации.

## 🧪 Dev Environment

Для ручного тестирования экспорта во все 7 бэкендов (включая SSL) используйте готовое Docker-окружение в папке `dev/`. Содержит все сервисы, TLS-сертификаты и Grafana — достаточно скопировать на любой сервер с Docker.

```bash
cd dev
docker compose -f compose.dev.yaml --profile=setup up tls   # генерация сертификатов (один раз)
docker compose -f compose.dev.yaml up -d                      # запуск всех бэкендов
```

Приложение запускается отдельно (из IDE или jar) и подключается к бэкендам на `localhost`.

👉 **[Подробная инструкция](dev/README.md)**

## 📋 Требования

*   **Java Runtime Environment (JRE):** Версия 25 или выше.
*   **1С:Предприятие:** Доступ к файлам журналов (`.lgp`, `.lgf`).
*   **Docker:** (Опционально) для контейнеризированного запуска.

### Проверенные версии хранилищ

Интеграционные тесты (`TestContainerImages`), smoke-стенд (`smoke-test/compose.smoke-test.yaml`) и dev-стенд (`dev/compose.dev.yaml`) выровнены на один набор версий:

| Хранилище | Проверенная версия | Клиент / протокол |
|---|---|---|
| **ClickHouse** | `25.8` | `clickhouse-jdbc` 0.10.0 |
| **Elasticsearch** | `9.3.1` | `elasticsearch-java` 9.2.4 |
| **OpenSearch** | `3.5.0` | `opensearch-java` 3.6.0 |
| **Logstash** | `9.3.1` | TCP JSON Lines |
| **Grafana Loki** | `3.6.7` | HTTP Push API (`/loki/api/v1/push`) |
| **Grafana Alloy** | `v1.13.0` | OTLP HTTP Protobuf |
| **VictoriaLogs** | `v1.48.0` | HTTP JSON Lines (`/insert/jsonline`) |

## 🛠 Установка

### Сборка из исходного кода

```bash
./mvnw clean package -DskipTests
```

После сборки исполняемый jar-файл будет находиться в `onec-log-server/target/onec-log-server-*-exec.jar` (для серверного режима) или `onec-log-cli/target/onec-log-cli-*-exec.jar` (для CLI).

Сборка работает без каких-либо внутренних зеркал: зависимости берутся из Maven Central. То же верно для Docker-образа — `docker build .` использует Maven Central, пока не задан build-arg `MAVEN_REPO_URL`.

## ⚙️ Конфигурация

Основные настройки задаются в `application.properties` или через переменные окружения.

Пример минимальной конфигурации для экспорта в ClickHouse:

```properties
onec.log.enabled=true
onec.log.portion=1000
onec.log.writing-max-dop=1

# Настройка ClickHouse
onec.log.clickhouse.enabled=true
onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/logs
onec.log.clickhouse.username=default
onec.log.clickhouse.password=
```

👉 **[Подробное руководство по конфигурации](docs/CONFIGURATION.md)**

## 📊 Мониторинг и Метрики

Приложение экспортирует метрики в формате Prometheus через Spring Boot Actuator.

*   **Endpoint:** `/actuator/prometheus` (требует аутентификации, роль ADMIN)
*   **Ключевые метрики:**
    *   `onec.log.events.exported` (Counter): Количество экспортированных событий.
    *   `onec.log.export.duration` (Timer): Время, затраченное на экспорт пакета.

Пример конфигурации Prometheus и Grafana см. в [документации по конфигурации](docs/CONFIGURATION.md#интеграция-с-prometheus-и-grafana).

## 💻 Использование CLI

Проект включает утилиту командной строки для разовых операций экспорта или проверки. CLI поддерживает экспорт в 7 сетевых хранилищ (ClickHouse, Elasticsearch, OpenSearch, Logstash, Loki, Alloy, VictoriaLogs) и вывод в stdout в форматах JSON, CSV и LOG (запись в файл — через перенаправление stdout).

```bash
# Экспорт в JSON (stdout)
java -jar onec-log-cli/target/onec-log-cli-*-exec.jar export /path/to/log.lgp --format=json

# Экспорт в Grafana Loki
java -jar onec-log-cli/target/onec-log-cli-*-exec.jar export /path/to/log.lgp \
  --target loki --loki-url "http://localhost:3100"
```

👉 **[Полный справочник команд CLI](docs/CLI.md)**

## 🏗 Архитектура

Система построена на модульной архитектуре с использованием Spring Boot. Основные компоненты включают парсер логов, конвертер данных и экспортеры (Writer). Web UI разработан с использованием Thymeleaf и кастомной CSS дизайн-системы.

👉 **[Обзор архитектуры](docs/ARCHITECTURE.md)**

## 🤝 Контрибьютинг

Разработка ведётся во внутреннем GitLab; GitHub-копия доступна только для чтения, поэтому Pull Requests и Issues здесь отключены. Соглашения по коммитам и процессу — в [CONTRIBUTING.md](CONTRIBUTING.md).

## 📄 Лицензия

Этот проект распространяется под лицензией MIT. Подробнее см. файл [LICENSE](LICENSE).
