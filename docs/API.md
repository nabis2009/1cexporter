# REST API Reference

Документация REST API для `1cexporter`. Все эндпоинты доступны по базовому URL приложения (по умолчанию `http://localhost:8080`).

## Аутентификация

API поддерживает два способа аутентификации:

- **HTTP Basic Authentication** — для программного доступа (заголовок `Authorization` на каждом запросе).
- **Form login** — POST на `/login` (логин через UI), сессия поддерживается cookie. Выход — `/logout`.

Учётные данные хранятся в файле `users.json` (путь настраивается через `onec.log.security.users-file`).

```bash
curl -u admin:password http://localhost:8080/api/status
```

### Роли и доступ

Поддерживаются две роли: `ADMIN` и `USER`. Часть эндпоинтов требует роль `ADMIN`:

| Раздел | Требуемая роль |
|--------|----------------|
| `/api/status` | `USER` или `ADMIN` |
| `/api/user` | `USER` или `ADMIN` |
| `/api/events`, `/api/events/export` | `USER` или `ADMIN` |
| `/api/config/**` (Configuration API) | `ADMIN` |
| `/api/storages`, `/api/storages/**` (Storages API) | `ADMIN` |
| `/api/exporters/**` (Exporters API) | `ADMIN` |
| `/api/admin/**` (Admin User API) | `ADMIN` |

Обычному пользователю (`USER`) доступны только `/api/status`, `/api/user` и `/api/events`. При недостатке прав возвращается `403 Forbidden`.

## Эндпоинты

### Status API

#### GET /api/status

Возвращает текущий статус экспорта.

**Ответ:**

```json
{
  "status": "RUNNING",
  "progress": -1.0,
  "processedEvents": 1500000,
  "eventsPerSecond": 5000,
  "lostEvents": 0,
  "activeExporters": 2,
  "totalExporters": 3,
  "waitingExporters": 1,
  "lastError": null,
  "exporters": [
    {
      "key": "cluster-1/db-accounting",
      "name": "db-accounting",
      "status": "RUNNING",
      "queueFill": 0.8,
      "eventsPerSecond": 3000,
      "storage": "ClickHouse",
      "storageUrl": "jdbc:clickhouse://localhost:8123/logs",
      "logPath": "/var/1c/logs/cluster-1/db-accounting",
      "portion": 1000,
      "writingMaxDop": 1,
      "lastExport": "5 сек назад",
      "lastError": null
    }
  ]
}
```

**Поля ответа:**

| Поле | Тип | Описание |
|------|-----|----------|
| `status` | string | Общий статус: `RUNNING`, `IDLE`, `WAITING` |
| `progress` | number | Процент выполнения (`-1` если выполняется, `0` если простой) |
| `processedEvents` | number | Общее количество обработанных событий |
| `eventsPerSecond` | number | Текущая скорость обработки |
| `lostEvents` | number | Общее количество потерянных событий |
| `activeExporters` | number | Количество выполняющихся экспортеров |
| `totalExporters` | number | Общее количество экспортеров |
| `waitingExporters` | number | Количество ожидающих/простаивающих экспортеров |
| `lastError` | string | Последняя ошибка (null если нет) |
| `exporters` | array | Детальная информация по каждому экспортеру |

---

### Configuration API

> Требуется роль `ADMIN`

#### GET /api/config

Возвращает текущую конфигурацию.

**Ответ:**

```json
{
  "enabled": true,
  "logFolder": "/var/1c/logs",
  "portion": 10000,
  "writingMaxDop": 1,
  "collectedFactor": 10,
  "timeZone": "Europe/Moscow",
  "readingTimeout": 5,
  "loadArchive": false,
  "maxConcurrentExporters": 3,
  "idlePauseMs": 1000,
  "logPath": "/var/1c/exporter-logs",
  "logRetentionDays": 30,
  "logMaxFileSizeMb": 100,
  "logFileEnabled": false,
  "logLevels": {},
  "spillDirectory": "/var/1c/spill",
  "spillMaxSizeMb": 1024,
  "spillReplayIntervalSeconds": 60,
  "spillPendingFiles": 0,
  "spillPendingSizeBytes": 0
}
```

#### GET /api/config/export-enabled

Возвращает флаг экспорта по умолчанию для новых экспортеров.

**Ответ:**

```json
{
  "enabled": true
}
```

#### POST /api/config

Обновляет конфигурацию.

**Запрос:**

```json
{
  "logFolder": "/var/1c/logs",
  "portion": 5000,
  "timeZone": "Europe/Moscow",
  "readingTimeout": 10,
  "loadArchive": false
}
```

**Поля запроса:**

| Поле | Тип | Обязательно | Ограничения / Описание |
|------|-----|-------------|------------------------|
| `enabled` | boolean | Нет | Включён ли экспорт по умолчанию |
| `logFolder` | string | Нет | Путь к директории логов (валидируется как безопасный путь) |
| `portion` | number | Нет | Размер пакета (1 – 1 000 000) |
| `writingMaxDop` | number | Нет | Степень параллелизма записи (1 – 64) |
| `collectedFactor` | number | Нет | Множитель буфера сбора (1 – 100) |
| `timeZone` | string | Нет | Временная зона |
| `readingTimeout` | number | Нет | Таймаут чтения в секундах (1 – 3600) |
| `loadArchive` | boolean | Нет | Режим загрузки архива |
| `maxConcurrentExporters` | number | Нет | Макс. число одновременных экспортеров (1 – 1000) |
| `idlePauseMs` | number | Нет | Пауза простоя в мс (20 – 60000) |
| `logPath` | string | Нет | Путь к файлам лога приложения (валидируется как безопасный путь) |
| `logRetentionDays` | number | Нет | Срок хранения логов в днях (1 – 365) |
| `logMaxFileSizeMb` | number | Нет | Макс. размер файла лога в МБ (1 – 10240) |
| `logFileEnabled` | boolean | Нет | Включена ли запись логов в файл |
| `logLevels` | object | Нет | Карта `logger → level` (макс. 10 записей; только разрешённые логгеры/уровни) |
| `spillDirectory` | string | Нет | Каталог disk spill буфера |
| `spillMaxSizeMb` | number | Нет | Макс. размер spill буфера в МБ (0 – 102400) |
| `spillReplayIntervalSeconds` | number | Нет | Интервал повторной отправки spill в секундах |
| `spillPendingFiles` | number | Нет | (read-only) Кол-во ожидающих файлов в spill буфере |
| `spillPendingSizeBytes` | number | Нет | (read-only) Размер ожидающих данных в spill буфере, байт |

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Успешное обновление |
| 400 | Некорректные данные или недопустимый путь |

---

### Storages API

> Требуется роль `ADMIN`

#### GET /api/storages

Возвращает список всех настроенных хранилищ.

**Ответ:**

```json
[
  {
    "id": "ch-main",
    "type": "clickhouse",
    "name": "Main ClickHouse",
    "url": "jdbc:clickhouse://localhost:8123/logs",
    "username": "default",
    "sslEnabled": false,
    "status": "CONNECTED",
    "lastError": null,
    "totalRows": 15000000,
    "totalSize": "2.5 GB",
    "exportersCount": 3
  }
]
```

#### GET /api/storages/{id}

Возвращает информацию о конкретном хранилище.

**Параметры пути:**

| Параметр | Описание |
|----------|----------|
| `id` | Идентификатор хранилища |

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Хранилище найдено |
| 404 | Хранилище не найдено |

#### POST /api/storages

Создаёт или обновляет хранилище.

**Запрос:**

```json
{
  "id": "ch-main",
  "type": "clickhouse",
  "name": "Main ClickHouse",
  "url": "jdbc:clickhouse://localhost:8123/logs",
  "username": "default",
  "password": "secret",
  "sslEnabled": false
}
```

**Поля запроса:**

| Поле | Тип | Обязательно | Описание |
|------|-----|-------------|----------|
| `id` | string | Нет | ID (генерируется если не указан) |
| `type` | string | Да | Тип (нижний регистр): `clickhouse`, `elasticsearch`, `opensearch`, `logstash`, `loki`, `alloy`, `victorialogs`, `file` |
| `name` | string | Да | Название |
| `url` | string | Нет | URL подключения (схемы: `http`, `https`, `jdbc`, `tcp`) |
| `username` | string | Нет | Имя пользователя |
| `password` | string | Нет | Пароль (write-only) |
| `sslEnabled` | boolean | Нет | Включить SSL |
| `sslInsecure` | boolean | Нет | Отключить проверку TLS-сертификата |
| `certPath` | string | Нет | Путь к сертификату |
| `keyPath` | string | Нет | Путь к ключу |
| `truststorePath` | string | Нет | Путь к truststore |
| `truststorePassword` | string | Нет | Пароль truststore (write-only) |
| `apiKey` | string | Нет | API-ключ (write-only) |
| `separation` | string | Нет | Разбиение индексов/таблиц: `H`, `D` или `M` |
| `bearerToken` | string | Нет | Bearer-токен (write-only) |
| `tenantId` | string | Нет | Идентификатор тенанта (Loki / VictoriaLogs) |
| `gzipEnabled` | boolean | Нет | Включить сжатие GZIP |
| `protobufEnabled` | boolean | Нет | Включить protobuf (OTLP) |
| `accountId` | string | Нет | Account ID |
| `projectId` | string | Нет | Project ID |
| `outputDirectory` | string | Нет | Каталог вывода (File) |
| `fileFormat` | string | Нет | Формат файла (File): `json`, `csv` или `log` |
| `maxFileSizeMb` | number | Нет | Макс. размер файла в МБ (File) |
| `rotationEnabled` | boolean | Нет | Включить ротацию файлов (File) |
| `deterministicIds` | boolean | Нет | Детерминированный `_id` документа (Elasticsearch / OpenSearch) |
| `refreshInterval` | string | Нет | Refresh interval шаблона индекса (Elasticsearch / OpenSearch): напр. `30s`, `1m`, `-1` |

#### DELETE /api/storages/{id}

Удаляет хранилище.

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 204 | Успешно удалено |
| 404 | Хранилище не найдено |

#### POST /api/storages/{id}/test

Тестирует подключение к хранилищу. Результат эфемерный — в `storages.json` не сохраняется.

**Ответ (успех):** `lastResponse` — время ответа в миллисекундах.

```json
{
  "id": "ch-main",
  "status": "CONNECTED",
  "lastResponse": "15"
}
```

**Ответ (ошибка):**

```json
{
  "id": "ch-main",
  "status": "ERROR",
  "lastError": "ClickHouse returned HTTP 403 (authentication/authorization)"
}
```

> `lastError` содержит только код состояния и категорию ошибки из фиксированного словаря. **Тело
> ответа удалённого сервиса не отражается** — иначе эндпоинт работал бы каналом эксфильтрации для
> любого хоста, достижимого с сервера. Тело доступно оператору в логе сервера на уровне `DEBUG`.

---

### Events API

#### GET /api/events

Поиск событий в логах.

**Параметры запроса:**

| Параметр | Тип | По умолчанию | Описание |
|----------|-----|--------------|----------|
| `page` | number | 0 | Номер страницы (начиная с 0) |
| `size` | number | 50 | Размер страницы (1-1000) |
| `level` | string | - | Фильтр по уровню события |
| `module` | string | - | Фильтр по модулю |
| `event` | string | - | Фильтр по типу события |
| `from` | string | - | Начало периода (ISO 8601) |
| `to` | string | - | Конец периода (ISO 8601) |

**Пример запроса:**

```bash
curl "http://localhost:8080/api/events?page=0&size=100&level=ERROR&from=2024-01-01T00:00:00"
```

**Ответ:**

```json
{
  "items": [
    {
      "dateTime": "2024-01-15T10:30:00",
      "level": "ERROR",
      "event": "SessionStartFailed",
      "module": "Platform",
      "user": "admin",
      "status": "Failed",
      "comment": "Connection timeout"
    }
  ],
  "totalItems": 150,
  "page": 0,
  "pageSize": 100,
  "totalPages": 2
}
```

#### GET /api/events/export

Экспорт событий в файл.

**Параметры запроса:**

| Параметр | Тип | По умолчанию | Описание |
|----------|-----|--------------|----------|
| `format` | string | json | Формат: `json`, `csv` |
| `level` | string | - | Фильтр по уровню |
| `module` | string | - | Фильтр по модулю |
| `event` | string | - | Фильтр по типу события |
| `from` | string | - | Начало периода |
| `to` | string | - | Конец периода |

**Пример:**

```bash
# Экспорт в JSON
curl -o events.json "http://localhost:8080/api/events/export?format=json&level=ERROR"

# Экспорт в CSV
curl -o events.csv "http://localhost:8080/api/events/export?format=csv"
```

**Заголовки ответа:**

| Формат | Content-Type | Content-Disposition |
|--------|--------------|---------------------|
| json | application/json | attachment; filename="events.json" |
| csv | text/csv | attachment; filename="events.csv" |

**Отказ хранилища во время выгрузки.**

Ответ отдаётся потоком, поэтому заголовки уходят клиенту до того, как прочитана вся выборка.
Если хранилище отказывает уже после этого, изменить статус нельзя — он останется `200`.
Признак неполной выгрузки приходится передавать в самом теле:

| Формат | Как выглядит обрыв |
|--------|--------------------|
| json | JSON-массив **не закрыт** (`]` отсутствует) — тело не парсится как валидный JSON |
| csv | последняя строка — `#ERROR: export aborted before completion` |

Клиенту следует проверять именно это, а не только код ответа: успешно завершённая выгрузка в JSON
всегда заканчивается `]`, а в CSV не содержит строк, начинающихся с `#`. Отказ **до** первого байта
отдаётся обычным статусом (`400`, `500`, `503`, `504`) и тела выгрузки не содержит.

---

### User API

#### GET /api/user

Возвращает информацию о текущем пользователе.

**Ответ:**

```json
{
  "username": "admin",
  "role": "ADMIN"
}
```

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Успех |
| 401 | Не авторизован |

#### PUT /api/user

Обновляет данные текущего пользователя (имя/пароль).

**Запрос:**

```json
{
  "currentPassword": "oldpassword",
  "username": "newusername",
  "newPassword": "newpassword"
}
```

**Поля запроса:**

| Поле | Тип | Обязательно | Описание |
|------|-----|-------------|----------|
| `currentPassword` | string | Да | Текущий пароль для подтверждения |
| `username` | string | Нет | Новое имя пользователя |
| `newPassword` | string | Нет | Новый пароль (4-128 символов) |

**Ограничения имени пользователя:**

- Максимум 64 символа
- Допустимые символы: `a-zA-Z0-9._-`

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Данные обновлены (требуется повторный вход) |
| 400 | Ошибка валидации |
| 401 | Не авторизован |

---

### Admin User API

> Требуется роль `ADMIN`

#### GET /api/admin/users

Возвращает список всех пользователей.

**Ответ:**

```json
[
  {
    "username": "admin",
    "role": "ADMIN",
    "enabled": true
  },
  {
    "username": "operator",
    "role": "USER",
    "enabled": true
  }
]
```

#### POST /api/admin/users

Создаёт нового пользователя.

**Запрос:**

```json
{
  "username": "newuser",
  "password": "password123",
  "role": "USER"
}
```

**Поля запроса:**

| Поле | Тип | Обязательно | Описание |
|------|-----|-------------|----------|
| `username` | string | Да | Имя пользователя (макс. 64 символа) |
| `password` | string | Да | Пароль (4-128 символов) |
| `role` | string | Нет | Роль: `ADMIN` или `USER` (по умолчанию `USER`) |

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 201 | Пользователь создан |
| 400 | Ошибка валидации |
| 409 | Пользователь уже существует |

#### PUT /api/admin/users/{username}

Обновляет пользователя.

**Запрос:**

```json
{
  "role": "ADMIN",
  "enabled": true,
  "password": "newpassword"
}
```

**Поля запроса:**

| Поле | Тип | Описание |
|------|-----|----------|
| `role` | string | Новая роль |
| `enabled` | boolean | Активен ли пользователь |
| `password` | string | Новый пароль (4-128 символов) |

**Защита последнего администратора:**

- Нельзя понизить роль последнего активного админа
- Нельзя отключить последнего активного админа

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Пользователь обновлён |
| 400 | Ошибка валидации или защита последнего админа |
| 404 | Пользователь не найден |

#### DELETE /api/admin/users/{username}

Удаляет пользователя.

**Ограничения:**

- Нельзя удалить свою учётную запись
- Нельзя удалить последнего администратора

**Коды ответа:**

| Код | Описание |
|-----|----------|
| 200 | Пользователь удалён |
| 400 | Ошибка (собственная учётная запись или последний админ) |
| 404 | Пользователь не найден |

---

### Exporters API

> Требуется роль `ADMIN`

#### GET /api/exporters

Возвращает список всех зарегистрированных экспортеров.

#### GET /api/exporters/{id}

Возвращает информацию о конкретном экспортере.

#### PUT /api/exporters/{id}

Обновляет регистрацию экспортера.

#### DELETE /api/exporters/{id}

Удаляет регистрацию экспортера.

#### POST /api/exporters/folders

Добавляет кластерную папку для мониторинга.

**Запрос:**

```json
{
  "folder": "/var/1c/logs/cluster-1",
  "storageIds": ["ch-main"],
  "mask": ".*",
  "template": "[IBNAME]",
  "enabled": true
}
```

> Поле `storageIds` (массив, обязательно непустой) — канонический способ указания хранилищ.
> Поле `storageId` (одиночное значение) поддерживается как устаревший алиас и при отсутствии
> `storageIds` преобразуется в `["<storageId>"]`.

#### POST /api/exporters/direct

Добавляет прямой экспортер для одной базы данных.

**Запрос:**

```json
{
  "path": "/var/1c/logs/db-accounting",
  "name": "db-accounting",
  "storageIds": ["ch-main"],
  "enabled": true
}
```

> Как и для `/folders`, используйте `storageIds` (массив, обязательно непустой);
> `storageId` — устаревший одиночный алиас.

#### POST /api/exporters/stop

Останавливает экспортер по ключу **и запрещает поднимать его обратно** до явного
`POST /api/exporters/start`. Без запрета остановка держалась бы не дольше минуты: планировщик
`ExporterRevivalScheduler` поднимает экспортёры включённых регистраций.

**Запрос:**

```json
{
  "key": "cluster-1/db-accounting|ch-main"
}
```

**Форма ключа значима:**

| Форма | Что останавливается | Что подавляется |
| :--- | :--- | :--- |
| `path\|storageId` (композитный) | один экспортёр | этот же ключ |
| `path` (голый путь) | все экспортёры пути | весь путь, **включая storageId, добавленные позже** |

**Ответ:**

```json
{
  "message": "Exporter stopped",
  "stopped": true,
  "persisted": true
}
```

`persisted: false` означает, что ключу не нашлось владельца среди регистраций в `exporters.json` —
так бывает у экспортёров, поднятых из `config.json`. Такая остановка живёт только в памяти и не
переживёт рестарт; в лог пишется WARN.

> **`stopped: false` не отменяет запись запрета.** Запрет ставится по ключу, а не по факту того, что
> нашёлся живой экспортёр: для голого пути это заявленная возможность («включая storageId,
> добавленные позже»). Обратная сторона — опечатка в `storageId` композитного ключа даёт
> `stopped: false`, но запрет всё равно уходит в регистрацию, и storage, заведённый позже с таким
> id, молча не стартует. Если `stopped: false` пришёл неожиданно, сверьте ключ с `suppressedKeys`
> регистрации и снимите лишнее через `/start`.

Ключ сопоставляется с регистрацией по границе каталога и по **самой длинной** совпавшей папке:
ключ из `/opt/cluster-bak/...` не попадёт в регистрацию `/opt/cluster`, а ключ из
`/opt/cluster/prod/...` достанется регистрации `/opt/cluster/prod`, а не `/opt/cluster`.

#### POST /api/exporters/start

Снимает запрет и поднимает экспортёры ровно по этому ключу. Watcher папки при этом **не
пересоздаётся** — соседние инфобазы регистрации не останавливаются и не перечитывают журнал.

**Запрос:** тот же формат, что у `/stop`.

**Ответ:**

```json
{
  "message": "Exporter started",
  "started": true,
  "exportersStarted": 1,
  "persisted": true
}
```

Голый путь снимает запрет и с самого пути, и со всех его композитных ключей. Обратное несимметрично:
если остановлен весь путь, запуск отдельного композитного ключа отклоняется с **409 Conflict** —
частичное снятие домысливать за оператора нельзя, надо запустить путь целиком.

**409 Conflict** возвращается и на ключ выключенной регистрации (`enabled: false`). Поднять её
экспортёр можно было бы прямо сейчас, но автостарт выключенные регистрации пропускает, так что после
рестарта он бы не вернулся. Включите регистрацию через `PUT /api/exporters/{id}`.

> **Гранулярность статуса.** Запрещённые ключи возвращаются в поле `suppressedKeys` каждой
> регистрации (`GET /api/exporters`) и рисуются в UI на уровне ключа. Статус самой регистрации
> остаётся грубым: пока жива хоть одна инфобаза папки, регистрация показывает `RUNNING` — одна
> остановленная инфобаза этого не меняет.

---

## WebSocket API

### /topic/status

WebSocket endpoint для real-time обновлений статуса экспорта.

**Подключение:**

```javascript
const socket = new SockJS('/ws-status');
const stompClient = Stomp.over(socket);

stompClient.connect({}, function(frame) {
    stompClient.subscribe('/topic/status', function(message) {
        const status = JSON.parse(message.body);
        console.log('Status update:', status);
    });
});
```

**Формат сообщений:**

Сообщения отправляются каждые 2 секунды (при наличии активных подключений) и содержат те же данные, что и `GET /api/status`.

---

## Actuator Endpoints

Spring Boot Actuator предоставляет дополнительные эндпоинты для мониторинга.

| Endpoint | Описание |
|----------|----------|
| `/actuator/health` | Состояние здоровья приложения (без аутентификации — для проб) |
| `/actuator/info` | Информация о приложении (требует аутентификации) |
| `/actuator/metrics` | Метрики приложения (требует аутентификации) |
| `/actuator/prometheus` | Метрики в формате Prometheus (роль ADMIN) |

**Пример проверки здоровья:**

```bash
curl http://localhost:8080/actuator/health
```

```json
{
  "status": "UP",
  "components": {
    "clickHouse": {"status": "UP"},
    "elasticSearch": {"status": "UP"},
    "openSearch": {"status": "UP"},
    "logstash": {"status": "UP"},
    "logstashCursor": {"status": "UP"},
    "loki": {"status": "UP"},
    "lokiCursor": {"status": "UP"},
    "alloy": {"status": "UP"},
    "alloyCursor": {"status": "UP"},
    "victoriaLogs": {"status": "UP"},
    "victoriaLogsCursor": {"status": "UP"},
    "exporters": {"status": "UP"},
    "spillBuffer": {"status": "UP"},
    "diskSpace": {"status": "UP"},
    "ping": {"status": "UP"}
  }
}
```

> **Примечание:** имена компонентов — camelCase (`clickHouse`, `elasticSearch`, `openSearch`, `victoriaLogs`),
> так как выводятся из имён бинов Spring. Компоненты хранилищ и их курсоров, а также `spillBuffer`
> отображаются только если соответствующее хранилище/функция настроено. Детализация (`details`)
> видна только аутентифицированным пользователям (`management.endpoint.health.show-details=when_authorized`).

---

## Коды ошибок

Большинство ошибок возвращаются в формате `{"error": "..."}`:

```json
{
  "error": "Описание ошибки"
}
```

**Исключение — ошибки bean-валидации (400).** При нарушении ограничений тела запроса
или query-параметров (`@Valid`, `@Min`, `@Pattern` и т.п.) возвращается карта
`поле → сообщение`, а не `{"error": ...}`:

```json
{
  "type": "Storage type must be one of: clickhouse, elasticsearch, ...",
  "portion": "Portion must not exceed 1000000"
}
```

| HTTP Code | Описание |
|-----------|----------|
| 400 | Bad Request — некорректные данные |
| 401 | Unauthorized — требуется аутентификация |
| 403 | Forbidden — недостаточно прав |
| 404 | Not Found — ресурс не найден |
| 409 | Conflict — конфликт (например, дубликат) |
| 500 | Internal Server Error — внутренняя ошибка |

---

## Swagger UI

При включённом OpenAPI доступна интерактивная документация:

- **Swagger UI:** `http://localhost:8080/swagger-ui.html`
- **OpenAPI JSON:** `http://localhost:8080/v3/api-docs`

Для включения добавьте зависимость `springdoc-openapi` (уже включена в проект).
