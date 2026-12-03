# Native Image для CLI

GraalVM Native Image позволяет скомпилировать `onec-log-cli` в нативный бинарник, который запускается без прогрева JVM и не требует установленной Java.

## Требования

### Локальная сборка

- **GraalVM JDK 25+** с компонентом `native-image`
- **4 GB+ RAM** для компиляции (рекомендуется 8-16 GB)
- **4+ CPU cores** (ускоряет компиляцию)
- **Linux/macOS**: GCC или Clang
- **Windows**: Visual Studio Build Tools 2022 (MSVC + Windows SDK)

### Установка GraalVM

```bash
# SDKMAN (рекомендуется)
sdk install java 25-graalce
sdk use java 25-graalce

# Проверка
java -version
native-image --version
```

Для Windows см. [NATIVE_IMAGE_RUNNERS.md](NATIVE_IMAGE_RUNNERS.md).

## Сборка

### Локальная сборка

```bash
./mvnw -Pnative package -DskipTests -pl onec-log-cli -am
```

Бинарник: `onec-log-cli/target/onec-log-cli` (Linux/macOS) или `onec-log-cli/target/onec-log-cli.exe` (Windows).

### Сборка в Docker (Linux)

Не требует установки GraalVM — всё собирается внутри контейнера:

```bash
docker build -f Dockerfile.native-linux -t onec-log-cli-native .
```

Результат — минимальный Docker-образ (~30-40 MB) на базе distroless:

```bash
docker run --rm onec-log-cli-native --version
docker run --rm -v /path/to/logs:/logs onec-log-cli-native export /logs/20231025000000.lgp --format json
```

### Извлечение бинарника из Docker-образа

```bash
CONTAINER_ID=$(docker create onec-log-cli-native)
docker cp "$CONTAINER_ID:/onec-log-cli" ./onec-log-cli
docker rm "$CONTAINER_ID"
chmod +x ./onec-log-cli
```

## Использование

Нативный бинарник принимает те же команды и опции, что и JVM-версия (см. [CLI.md](CLI.md)), но без префикса `java -jar`:

```bash
# Справка
./onec-log-cli --help
./onec-log-cli --version

# Экспорт в JSON (stdout)
./onec-log-cli export /path/to/20231025000000.lgp --format json

# Экспорт в CSV (stdout)
./onec-log-cli export /path/to/20231025000000.lgp --format csv > output.csv

# Экспорт в ClickHouse
./onec-log-cli export /path/to/20231025000000.lgp \
  --target clickhouse \
  --ch-url "jdbc:clickhouse://localhost:8123/default"

# Экспорт в Elasticsearch
./onec-log-cli export /path/to/20231025000000.lgp \
  --target elasticsearch \
  --es-hosts "http://localhost:9200" \
  --es-index "onec-logs"

# Статус
./onec-log-cli status
```

## Тестирование

Скрипт `scripts/test-native-image.sh` выполняет интеграционное тестирование нативного бинарника:

```bash
# С автогенерацией тестовых данных
./scripts/test-native-image.sh

# С существующими логами
./scripts/test-native-image.sh /path/to/1Cv8Log
```

Тестовые сценарии:
1. Базовые команды (`--help`, `--version`, `export --help`)
2. Экспорт в JSON (stdout) с валидацией JSON
3. Экспорт в CSV (stdout) с проверкой заголовков
4. Экспорт в ClickHouse (запускает контейнер через Docker)
5. Экспорт в Elasticsearch (запускает контейнер через Docker)
6. Обработка ошибок (несуществующий файл, неизвестный target)

## Обновление reflection-конфигурации

При добавлении новых зависимостей или изменении используемых классов необходимо обновить конфигурацию reflection. Скрипт `collect-reachability-metadata.sh` автоматизирует сбор метаданных через GraalVM Tracing Agent:

```bash
# Предварительно собрать JAR
./mvnw clean package -DskipTests -pl onec-log-cli -am

# Базовый запуск (stdout-сценарии)
./onec-log-cli/collect-reachability-metadata.sh

# С тестированием ClickHouse и Elasticsearch
./onec-log-cli/collect-reachability-metadata.sh \
  --ch-url "jdbc:clickhouse://localhost:8123/default" \
  --es-hosts "http://localhost:9200"

# Merge-режим (слияние с существующей конфигурацией)
./onec-log-cli/collect-reachability-metadata.sh --merge
```

После сбора скрипт покажет команды для копирования обновлённых файлов в `src/main/resources/META-INF/native-image/`. Проверьте diff перед копированием и пересоберите native image для проверки.

### Файлы конфигурации

Конфигурация Native Image расположена в `onec-log-cli/src/main/resources/META-INF/native-image/com.onec.log/onec-log-cli/`:

| Файл | Назначение |
|------|-----------|
| `native-image.properties` | Аргументы компиляции (`--no-fallback`, протоколы, build-time init) |
| `reflect-config.json` | Классы, требующие reflection (CLI, Jackson, Caffeine, Logback, ClickHouse, Elasticsearch) |
| `resource-config.json` | Ресурсы для включения в образ (application.yaml, logback.xml, Spring factories) |
| `serialization-config.json` | Конфигурация сериализации |
| `agent-filter.json` | Фильтр для Tracing Agent (исключает JDK/Spring AOT шум) |

> **С 2.9** в профиле `native` включён `metadataRepository`, поэтому метаданные сторонних библиотек подтягиваются из репозитория GraalVM, а `reflect-config.json` несёт классы самого проекта. Добавлены все семь сетевых таргетов экспорта (раньше было два: ClickHouse и Elasticsearch; восьмой, `stdout`, хранилища не создаёт) и Jackson 3 (`tools.jackson`) — CLI сериализует именно им, а зарегистрирован был только Jackson 2. Покрытие проверяется smoke-тестами в джобе `native-build-linux`: чистота stdout и доступность каждого таргета — экспорт реального `.lgp` на закрытый порт, то есть до отказа по сети успевают отработать и создание writer'а, и сериализация.

> **Что именно покрывает репозиторий метаданных, задаёт версия `native-maven-plugin`, а не флаг
> `metadataRepository`.** Архив выкачивается как `graalvm-reachability-metadata` той же версии, что
> и плагин, поэтому «включён» не значит «покрывает». Так и вышло с lz4: у плагина `0.11.5` в архиве
> не было записи `at.yawk.lz4:lz4-java` ни для одной версии, ClickHouse грузит `LZ4Factory` через
> `loadClass` + поле `INSTANCE`, и при включённом флаге пришлось держать 82 ручные записи
> `net.jpountz.**`. С `1.1.11` запись есть (`1.10.4`, `tested-versions` до `1.11.2`), ручные записи
> сняты. Отсюда практика: если библиотека падает в рантайме нативного бинарника, сначала смотрим в
> лог сборки, попала ли она в применённые директории —
> `[graalvm reachability metadata repository for <координаты>]: Configuration directory is ...`, — и
> если не попала, поднимаем плагин. Ручная регистрация — последнее средство, а не первое.

> Версия зависимости тоже участвует: точный каталог берётся по её версии, а при промахе плагин
> откатывается на запись с `"latest": true` («Configuration directory not found. Trying latest
> version»). На lz4 этот откат был рабочей схемой, пока драйвер стоял на `clickhouse-jdbc:0.9.6`:
> тот тянул `lz4-java:1.10.2`, а опубликован каталог `1.10.4`, и нативный бинарник с таким
> сочетанием проходил smoke таргета `clickhouse`. Откат, однако, незакреплён — куда он приведёт,
> решает апстрим, помечая `latest` у себя. С `clickhouse-jdbc:0.10.0` (`lz4-java:1.10.4` объявлен на
> верхнем уровне) версия драйвера совпадает с опубликованным каталогом точно, так что на откат мы
> больше не опираемся — подтверждает это, как и раньше, smoke таргета `clickhouse` в джобе
> `native-build-linux`. Апгрейд драйвера держал дефект таймзоны, не связанный с native; он разобран
> в #71 и снят вместе с этим апгрейдом.

> Записи `includeClasses` в `agent-filter.json` ничего не включают: у агента правило по умолчанию — «включить всё», и работают только `excludeClasses`. Они оставлены как перечень пакетов, за которыми следим при перегенерации конфигурации, — не как фильтр.

## Известные ограничения

- **Динамическая загрузка классов** не поддерживается — все классы должны быть известны на этапе компиляции
- **Reflection** требует явной регистрации в `reflect-config.json` — при добавлении новых зависимостей, использующих reflection, необходимо обновить конфигурацию
- **Время компиляции** — сборка native image занимает 5-15 минут и требует значительных ресурсов (RAM, CPU)
- **Размер бинарника** — нативный бинарник занимает ~80-120 MB (но не требует JVM)
- **Отладка** затруднена — нет JVM-инструментов (JMX, Flight Recorder, heap dump), для отладки используйте JVM-версию
- **Protobuf-сообщения OTLP нельзя логировать целиком.** `ExportLogsServiceRequest`,
  `ExportLogsServiceResponse` и `ExportLogsPartialSuccess` (таргет `alloy`) читаются и пишутся только
  через сгенерированные геттеры — этот путь reflection не использует и записей в `reflect-config.json`
  не требует. А вот `toString()` на таком сообщении (в том числе неявный — передача объекта как
  `{}`-аргумента SLF4J) идёт через дескрипторы и инициализирует `FieldAccessorTable`, то есть
  reflection. **В тестах на JVM это не проявится, упадёт только нативный бинарник.** Логировать
  надо конкретные значения: `getRejectedLogRecords()`, `getErrorMessage()`.

## Troubleshooting

### Ошибка: `ClassNotFoundException` или `NoSuchMethodException` в runtime

**Причина:** Класс или метод использует reflection, но не зарегистрирован — ни в `reflect-config.json`,
ни в метаданных, которые подтянул `metadataRepository`.

**Решение:** Если класс из сторонней библиотеки, сначала проверьте, дошли ли до неё метаданные, —
ручная регистрация чужих классов копится десятками и устаревает молча:

```bash
# Попала ли библиотека в применённые директории метаданных
grep 'reachability metadata repository for' <лог сборки>
```

Строка `Configuration directory is <координаты>/<версия>` означает, что метаданные применены и
проблема в другом. Если библиотеки в списке нет вовсе — её нет в архиве текущей версии
`native-maven-plugin`; посмотрите, появилась ли она в более новой
([список версий](https://repo1.maven.org/maven2/org/graalvm/buildtools/native-maven-plugin/)), и
поднимите плагин в `onec-log-cli/pom.xml`.

Для классов самого проекта (и когда репозиторий метаданных библиотеку не покрывает) запустите сбор:

```bash
./onec-log-cli/collect-reachability-metadata.sh --merge
```

### Ошибка: `MissingResourceException`

**Причина:** Ресурс не включён в native image.

**Решение:** Добавьте паттерн ресурса в `resource-config.json`:

```json
{"pattern": "\\Qpath/to/resource.properties\\E"}
```

### Ошибка сборки: `OutOfMemoryError` во время компиляции

**Причина:** Недостаточно памяти для GraalVM Native Image компилятора.

**Решение:** Увеличьте доступную память:

```bash
# Linux/macOS
export MAVEN_OPTS="-Xmx8g"
./mvnw -Pnative package -DskipTests -pl onec-log-cli -am

# Windows (PowerShell)
$env:MAVEN_OPTS="-Xmx8g"
.\mvnw -Pnative package -DskipTests -pl onec-log-cli -am
```

### Ошибка: `UnsupportedFeatureException: Proxy class defined by interfaces [...] not found`

**Причина:** JDK Proxy не зарегистрирован для native image.

**Решение:** Используйте GraalVM Tracing Agent для автоматического обнаружения прокси-классов:

```bash
./onec-log-cli/collect-reachability-metadata.sh --merge
```

Tracing Agent сгенерирует `proxy-config.json` в директории конфигурации Native Image.

### Windows: `cl.exe not found` или `link.exe not found`

**Причина:** Visual Studio Build Tools не настроены в PATH.

**Решение:** Выполните сборку из `x64 Native Tools Command Prompt for VS 2022`. Подробная инструкция по настройке окружения Windows — в [NATIVE_IMAGE_RUNNERS.md](NATIVE_IMAGE_RUNNERS.md#windows-runner).

## Связанная документация

- [CLI.md](CLI.md) — справочник команд CLI
- [NATIVE_IMAGE_RUNNERS.md](NATIVE_IMAGE_RUNNERS.md) — настройка CI runners для сборки Native Image
