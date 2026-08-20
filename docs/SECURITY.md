# Руководство по безопасности

Документация по настройке аутентификации и авторизации в `1cexporter`.

## Обзор

`1cexporter` поддерживает два способа аутентификации, оба включены одновременно (`SecurityConfig.java`):

- **HTTP Basic Authentication** — для REST API и автоматизированных клиентов (`curl`, скрипты).
- **Form Login** — для Web UI: страница входа `/login`, выход через `/login?logout`.

Учётные данные хранятся в JSON-файле. Система поддерживает ролевую модель доступа с двумя ролями: `ADMIN` и `USER`.

## Файл пользователей (users.json)

### Расположение

Путь к файлу настраивается через параметр:

```properties
onec.log.security.users-file=users.json
```

**По умолчанию:**
- Development: `onec-log-server/users.json`
- Docker: `/app/users.json` (задаётся через `ONEC_LOG_SECURITY_USERS_FILE`)

### Автоматическая инициализация

При первом запуске, если файл не существует, система автоматически создаёт его с учётной записью по умолчанию:

```json
[
  {
    "username": "admin",
    "password": "$2a$12$...",
    "role": "ADMIN",
    "enabled": true
  }
]
```

> **Важно:** Пароль по умолчанию — `admin`. Смените его сразу после первого входа!

### Формат файла

```json
[
  {
    "username": "admin",
    "password": "$2a$12$hashedPasswordHere",
    "role": "ADMIN",
    "enabled": true
  },
  {
    "username": "operator",
    "password": "$2a$12$anotherHashedPassword",
    "role": "USER",
    "enabled": true
  }
]
```

### Поля

| Поле | Тип | Обязательно | Описание |
|------|-----|-------------|----------|
| `username` | string | Да | Уникальное имя пользователя |
| `password` | string | Да | Пароль, хешированный BCrypt |
| `role` | string | Нет | Роль: `ADMIN` или `USER`. Если поле отсутствует в записи массива, применяется роль `USER` (см. `UserCredentials.effectiveRole()`). Исключение: одноразовая миграция старого формата (один объект) присваивает `ADMIN` записи без роли — см. раздел «Миграция формата» |
| `enabled` | boolean | Нет | Активен ли пользователь (по умолчанию `true`) |

### Миграция формата

Система автоматически мигрирует старый формат (один объект) в новый (массив). При миграции запись без поля `role` получает роль `ADMIN` (для обратной совместимости с единственным администратором старого формата). Это поведение применяется **только** на пути одноразовой миграции; в обычном массиве записи без роли трактуются как `USER`.

**Старый формат:**
```json
{
  "username": "admin",
  "password": "$2a$12$..."
}
```

**Новый формат:**
```json
[
  {
    "username": "admin",
    "password": "$2a$12$...",
    "role": "ADMIN",
    "enabled": true
  }
]
```

---

## Роли и права доступа

### ADMIN

Полный доступ ко всем функциям:

- Просмотр и изменение конфигурации
- Управление хранилищами
- Просмотр логов и статуса
- Управление пользователями (`/api/admin/users`)
- Доступ к административному интерфейсу

### USER

Ограниченный доступ:

- Просмотр статуса экспорта
- Просмотр событий логов
- Изменение собственного пароля/имени
- **Нет доступа** к управлению пользователями
- **Нет доступа** к изменению конфигурации

---

## Валидация учётных данных

### Имя пользователя

- Максимальная длина: 64 символа
- Допустимые символы: `a-zA-Z0-9._-`
- Регулярное выражение: `^[a-zA-Z0-9._-]+$`

### Пароль

- Минимальная длина: 4 символа
- Максимальная длина: 128 символов
- Хеширование: BCrypt (cost factor 12)

---

## Защитные механизмы

### Защита последнего администратора

Система предотвращает блокировку доступа к приложению:

1. **Нельзя удалить** последнего активного администратора
2. **Нельзя понизить роль** последнего активного администратора до `USER`
3. **Нельзя отключить** (`enabled: false`) последнего активного администратора

При попытке выполнить эти действия API вернёт ошибку 400 Bad Request.

### Защита от самоудаления

Пользователь не может удалить свою собственную учётную запись через API.

### Инвалидация сессии

При изменении пользователем своего имени или пароля через `/api/user` текущая сессия автоматически инвалидируется, требуя повторного входа.

---

## API управления пользователями

### Список пользователей

```bash
curl -u admin:password http://localhost:8080/api/admin/users
```

```json
[
  {"username": "admin", "role": "ADMIN", "enabled": true},
  {"username": "operator", "role": "USER", "enabled": true}
]
```

### Создание пользователя

```bash
curl -u admin:password -X POST \
  -H "Content-Type: application/json" \
  -d '{"username": "newuser", "password": "secret123", "role": "USER"}' \
  http://localhost:8080/api/admin/users
```

### Изменение роли/статуса

```bash
curl -u admin:password -X PUT \
  -H "Content-Type: application/json" \
  -d '{"role": "ADMIN", "enabled": true}' \
  http://localhost:8080/api/admin/users/operator
```

### Сброс пароля

```bash
curl -u admin:password -X PUT \
  -H "Content-Type: application/json" \
  -d '{"password": "newpassword"}' \
  http://localhost:8080/api/admin/users/operator
```

### Отключение пользователя

```bash
curl -u admin:password -X PUT \
  -H "Content-Type: application/json" \
  -d '{"enabled": false}' \
  http://localhost:8080/api/admin/users/operator
```

### Удаление пользователя

```bash
curl -u admin:password -X DELETE \
  http://localhost:8080/api/admin/users/operator
```

---

## Изменение собственных данных

Любой авторизованный пользователь может изменить свои данные:

### Изменение пароля

```bash
curl -u operator:oldpassword -X PUT \
  -H "Content-Type: application/json" \
  -d '{"currentPassword": "oldpassword", "newPassword": "newpassword"}' \
  http://localhost:8080/api/user
```

### Изменение имени пользователя

```bash
curl -u operator:password -X PUT \
  -H "Content-Type: application/json" \
  -d '{"currentPassword": "password", "username": "newname"}' \
  http://localhost:8080/api/user
```

> **Примечание:** После успешного изменения требуется повторный вход.

---

## Конфигурация в Docker

### docker-compose.yaml

```yaml
services:
  1cexporter:
    image: 1cexporter:latest
    environment:
      - ONEC_LOG_SECURITY_USERS_FILE=/app/users.json
    volumes:
      - ./users.json:/app/users.json
```

### Создание хешированного пароля

Для ручного создания `users.json` можно сгенерировать BCrypt хеш:

**С помощью Python:**

```python
import bcrypt
password = "mypassword".encode('utf-8')
hashed = bcrypt.hashpw(password, bcrypt.gensalt(12))
print(hashed.decode('utf-8'))
```

**С помощью htpasswd:**

```bash
htpasswd -nbBC 12 "" "mypassword" | tr -d ':\n' | sed 's/$2y/$2a/'
```

**С помощью Spring Boot CLI:**

```bash
spring encodepassword mypassword
```

---

## Аудит

Все действия по управлению пользователями логируются через `AuditLogger`:

- Действие (создание, обновление, удаление пользователя)
- Принципал (кто выполнил действие)
- Цель (над кем выполнено действие)
- IP-адрес клиента (с поддержкой `X-Forwarded-For`)
- Результат (SUCCESS/FAILURE) и причина

Аудит-записи помечаются маркером `AUDIT`. Успешные операции (`SUCCESS`) логируются на уровне **INFO**, неуспешные (`FAILURE`) — на уровне **WARN** (`AuditLogger.java`). Это позволяет настраивать отдельную маршрутизацию и алертинг по неудачным попыткам через конфигурацию Logback/Log4j.

---

## Шифрование паролей хранилищ (storages.json)

Пароли, API-ключи и токены, настроенные для подключений к бэкендам (ClickHouse, Elasticsearch и др.), хранятся в `storages.json` в зашифрованном виде.

### Механизм

- **Алгоритм:** AES-256-GCM (authenticated encryption)
- **IV:** 12 байт, случайный для каждого значения
- **Формат:** `{enc}` + Base64(IV + ciphertext + GCM tag)
- **Ключ:** 256-бит, хранится в файле `.storages.key` рядом с `storages.json`

### Шифруемые поля

| Поле | Описание |
|------|----------|
| `password` | Пароль подключения к бэкенду |
| `apiKey` | API-ключ (Elasticsearch, OpenSearch, Logstash) |
| `bearerToken` | Bearer-токен (Loki, Alloy, VictoriaLogs) |
| `truststorePassword` | Пароль Java truststore для SSL |

### Пример

**В памяти (plain text):**
```json
"password": "mysecretpass"
```

**В файле (encrypted):**
```json
"password": "{enc}C2TPxY/dRmjF6xsv6NcG3mcUB/kAzszblBulN3rq1UE9YEAd1X94Ag=="
```

### Управление ключом

- При первом запуске ключ генерируется автоматически и сохраняется в `.storages.key`
- Ключ — Base64-encoded, 256 бит (44 символа)
- При утере ключа потребуется заново ввести пароли хранилищ через Web UI или REST API

### Автоматическая миграция

При загрузке `storages.json` с незашифрованными паролями (без префикса `{enc}`) система автоматически шифрует их и перезаписывает файл. Это обеспечивает бесшовный переход при обновлении.

### Защита файлов

```bash
# Ограничить доступ к ключу шифрования
chmod 600 .storages.key

# Ограничить доступ к storages.json
chmod 600 storages.json
```

> **Важно:** Файл `.storages.key` не должен попадать в систему контроля версий. Добавьте `.storages.key` в `.gitignore`.

---

## Защита от CSRF

Проверка CSRF-токена **отключена** для эндпоинтов `/api/**` (`SecurityConfig.java`), поскольку REST API использует HTTP Basic Authentication со stateless-учётными данными в заголовке `Authorization`. Браузер не присылает этот заголовок автоматически при cross-origin запросах.

Вместо CSRF-токена применяются компенсирующие механизмы:

- **`OriginValidationFilter`** — для мутирующих запросов (POST, PUT, DELETE, PATCH) к `/api/**` проверяет соответствие заголовков `Origin`/`Referer` хосту запроса. Для запросов с телом (POST, PUT, PATCH) дополнительно требуется `Content-Type: application/json`, что блокирует cross-site отправку HTML-форм (`application/x-www-form-urlencoded`, `multipart/form-data`).
- **SameSite=Lax cookies** — сессионная cookie не отправляется браузером при cross-site POST-запросах (`server.servlet.session.cookie.same-site=lax`). Флаг `Secure` включён по умолчанию (`server.servlet.session.cookie.secure=true`), поэтому cookie не уходит по открытому HTTP; `HttpOnly` закрывает её от JavaScript. **`SameSite=Strict` намеренно не используется** — он ломает возврат на страницу после form-login и SockJS-хендшейк `/ws-status`.

> **Внимание при апгрейде:** с `Secure=true` вход в UI по `http://` перестаёт работать — браузер не сохраняет такую cookie. Для локальной работы без TLS задайте `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`, для production поставьте HTTPS-прокси (см. [Reverse Proxy с HTTPS](#reverse-proxy-с-https)). Подробности — в [RUNBOOKS.md](RUNBOOKS.md#апгрейд-27--28-security-hardening-сервера).
- **CORS-политика** — ограничивает разрешённые источники.

> **Внимание:** Запросы **без** заголовков `Origin` и `Referer` проходят валидацию `OriginValidationFilter` намеренно — это нужно для API-first клиентов (`curl`, Postman, server-to-server), которые не отправляют эти заголовки. Защита таких запросов обеспечивается HTTP Basic-аутентификацией.

---

## Исходящие подключения (проверка хранилищ)

`POST /api/storages/{id}/test` заставляет сервер сходить на адрес из конфигурации хранилища.
Эндпоинт доступен только роли **ADMIN**, и это основной контроль: администратор и так задаёт
адреса, по которым приложение ходит постоянно.

Что сделано, чтобы скомпрометированная админ-сессия не превращалась в прокси внутрь сети:

- **тело ответа удалённого сервиса не возвращается клиенту.** В `lastError` попадает только код
  состояния и категория из фиксированного словаря (`authentication/authorization`, `not found`,
  `timeout`, `rate limited`, `client error`, `server error`, `redirect`). Тело пишется в лог
  сервера на уровне `DEBUG`;
- **тело не читается вовсе** там, где оно не нужно (VictoriaLogs, Alloy): недобросовестный
  эндпоинт иначе мог бы влить неограниченный ответ в heap на каждый вызов;
- **текст исключения обрезается** до 300 символов и проходит санитизацию перед записью в лог и
  перед возвратом в API.

> **Что остаётся каналом разведки (осознанно).** Различимы код состояния, время ответа и сам
> факт «соединение установлено / отказано / таймаут» для произвольного `host:port`. Дени-лист
> loopback- и приватных диапазонов **не вводится**: легитимные бэкенды почти всегда находятся во
> внутренней сети, и такой список либо ломал бы штатные конфигурации, либо (будучи выключенным по
> умолчанию) не давал бы защиты.

---

## Ограничение частоты запросов (Rate Limiting)

`RateLimitFilter` реализует ограничение частоты запросов по IP-адресу клиента на базе библиотеки Bucket4j (алгоритм token bucket). Для каждого уникального IP создаётся собственный «ведро» токенов, хранящееся в кеше Caffeine.

- При превышении лимита возвращается HTTP **429 Too Many Requests** с телом JSON и заголовком `X-Rate-Limit-Retry-After-Seconds`. Для успешных запросов добавляется заголовок `X-Rate-Limit-Remaining`.
- При внутренней ошибке фильтра действует политика **fail-open** (запрос пропускается), чтобы не блокировать легитимный трафик.
- Метрики Micrometer: `onec.log.ratelimit.cache.size`, `onec.log.ratelimit.rejected`.

> **Важно:** Rate limiting по умолчанию **ОТКЛЮЧЁН** (`enabled=false`). Включите его в production, особенно если приложение доступно из недоверенной сети.

## Блокировка учётной записи

Дополняет rate limiting и, в отличие от него, **включена по умолчанию**. После
`onec.log.security.lockout.max-attempts` (5) неудачных входов в пределах окна
(`window`, 15 минут) учётная запись блокируется на `lockout-duration` (15 минут).

Ключевые свойства механизма:

- **ключ — имя пользователя, не IP.** Per-IP лимит выключен по умолчанию и обходится сменой
  адреса; подбор пароля вынужден раз за разом называть один и тот же аккаунт;
- **проверка идёт до сверки пароля** (`accountNonLocked` в `DaoAuthenticationProvider`), поэтому
  заблокированная запись не тратит BCrypt-cost, а кеш успешных сверок в `CachingPasswordEncoder`
  блокировку обойти не может;
- **регистр не важен:** попытки против `ADMIN`, `Admin` и `admin` учитываются вместе;
- **активная блокировка не продлевается** новыми попытками — иначе аккаунт администратора можно
  было бы держать заблокированным бесконечно;
- **счётчики учитывают и несуществующие имена**, но блокировка создаётся только для реальных
  учётных записей: иначе флуд случайными именами вытеснял бы запись о блокировке;
- **смена собственного пароля** (`PUT /api/user` с неверным `currentPassword`) учитывается тоже —
  этот путь идёт мимо `AuthenticationManager` и иначе остался бы неограниченным оракулом подбора.

Состояние хранится **в памяти**: запись на диск при каждой неудачной попытке дала бы
неаутентифицированному клиенту рычаг дисковой нагрузки через ту же блокировку, что обслуживает
чтение, и противоречила бы защите файла учётных данных. Следствия: перезапуск снимает все
блокировки (это и есть путь восстановления), и установка предполагается однонодовой.

**Остаточный сайд-канал, принятый осознанно:** заблокированная существующая учётная запись
отвечает быстрее живой, потому что не выполняется сверка пароля. Код ответа при этом одинаков
(401), то есть оракула перечисления пользователей по ответу нет.

**Отказ в обслуживании администратору.** Механизм по построению позволяет анониму заблокировать
известную учётную запись на 15 минут, повторяемо. Это осознанный компромисс: альтернатива —
неограниченный подбор пароля. Путь восстановления — в
[RUNBOOKS.md](RUNBOOKS.md#учётная-запись-заблокирована-подбором).

Метрики: `onec.log.auth.failures`, `onec.log.auth.lockouts`. Событие аудита при блокировке —
`action=ACCOUNT_LOCKED`.

### Конфигурация (`onec.log.rate-limit.*`)

| Параметр | По умолчанию | Описание |
|----------|--------------|----------|
| `enabled` | `false` | Включение/отключение rate limiting |
| `capacity` | `100` | Ёмкость «ведра» (макс. число токенов) |
| `refill-tokens` | `100` | Сколько токенов восполняется за период |
| `refill-period` | `1m` | Период восполнения токенов |
| `cache-max-size` | `10000` | Макс. число IP-«вёдер» в кеше Caffeine |
| `cache-expire-after-access` | `10m` | Время жизни записи кеша после последнего доступа |
| `ipv6-prefix-length` | `64` | Префикс, по которому группируются IPv6-клиенты (`/64` на абонента — иначе один клиент выдаёт 2^64 ключей) |

> **Ключ bucket-а — это результат резолвинга клиентского IP.** Пока при
> `trust-forwarded-headers=true` брался крайний левый элемент `X-Forwarded-For`, клиент менял его
> на каждый запрос и получал новый bucket, то есть лимит не срабатывал вовсе, а вытеснение кеша
> выбрасывало записи легитимных клиентов. Разбор цепочки по списку доверенных прокси описан в
> [CONFIGURATION.md](CONFIGURATION.md#определение-клиентского-ip-за-обратным-прокси).

---

## Эндпоинты Actuator

Правила задаёт отдельная цепочка `SecurityConfig.actuatorSecurityFilterChain`, которая матчит
эндпоинты через `EndpointRequest`, а не по строковым путям — поэтому они действуют и при выносе
actuator на отдельный `management.server.port`.

| Эндпоинт | Доступ | Почему так |
| :--- | :--- | :--- |
| `/actuator/health` и подпути (`liveness`, `readiness`) | без аутентификации | Пробы Docker/Kubernetes и smoke-тест ходят без учётных данных. Детализация закрыта: `show-details=when_authorized` |
| `/actuator/prometheus` | роль **ADMIN** | Полный дамп метрик с тегами: имена информационных баз и БД, пути, размеры очередей, состояния circuit breaker |
| `/actuator/info` | аутентификация | Версии приложения, Spring Boot, Java, uptime — читает страница Health и дашборд |
| `/actuator/metrics/**` | аутентификация | Точечные значения метрик, их читает UI |
| `/actuator` (links) и всё прочее | аутентификация | |

> **Асимметрия названа намеренно.** `prometheus` требует ADMIN, а `metrics` — просто
> аутентификации, поэтому обычный пользователь не получит дамп целиком, но выборочно прочитает те
> же значения через `/actuator/metrics/{name}`. Это цена работоспособности страницы Health,
> которая именно так и устроена. Считать `metrics` защитой от инсайдера нельзя — защита здесь в
> том, что анонимный доступ закрыт полностью.

Технические детали цепочки, каждая из которых нужна:

- **`SessionCreationPolicy.NEVER`, не `STATELESS`.** `STATELESS` подменяет `SecurityContextRepository`
  на request-scoped, то есть контекст из сессии не читается вовсе — браузерные запросы UI пришли бы
  анонимными, и страница Health с дашбордом опустели бы.
- **Request cache отключён.** `NEVER` управляет только репозиторием контекста; сохранение запроса
  перед entry point создало бы сессию на каждый анонимный скрейп.
- **Entry point отвечает 401 без `WWW-Authenticate`** — иначе браузер поднимал бы нативный диалог
  логина поверх UI после истечения сессии. `curl -u` и Prometheus `basic_auth` шлют заголовок
  превентивно и не задеты.

**Скрейп Prometheus** теперь требует учётных данных:

```yaml
scrape_configs:
  - job_name: "1cexporter"
    metrics_path: "/actuator/prometheus"
    basic_auth:
      username: admin
      password_file: /etc/prometheus/scrape_password
```

`management.info.os` выключен (потребителей нет), `management.info.java` оставлен — его читает UI,
а анонимного доступа к `/actuator/info` больше нет.

---

## Рекомендации по безопасности

### Production-развёртывание

1. **Смените пароль по умолчанию** сразу после первого запуска
2. **Используйте HTTPS** — настройте SSL/TLS через reverse proxy (nginx, Traefik)
3. **Ограничьте доступ** к `storages.json` (chmod 600). Для `users.json` и `.storages.key` это делается автоматически — см. [Защита файлов](#защита-файлов)
4. **Используйте сильные пароли** (минимум 12 символов, смешанные регистры, цифры)
5. **Регулярно ротируйте** пароли администраторов
6. **Резервное копирование:** при бэкапе `storages.json` обязательно копируйте и `.storages.key`
7. **Скрейп Prometheus** — заведите отдельную учётную запись ADMIN: `/actuator/prometheus` требует аутентификации
8. **Включите rate limiting** (`onec.log.rate-limit.enabled=true`) для защиты от перебора паролей и DDoS

### Защита файлов

`users.json` создаётся с правами `rw-------` (только владелец) — права выставляются на временном
файле в момент создания, а не `chmod`-ом после записи: между двумя вызовами существовало бы окно,
в котором BCrypt-хэши доступны любому локальному процессу. `ATOMIC_MOVE` переносит режим
временного файла на целевой, поэтому права сохраняются и при каждой последующей правке
пользователей. То же делает `FieldEncryptor` для `.storages.key`.

**При апгрейде** файл, созданный прежней версией по umask (обычно `0644`), сужается до
`rw-------` при старте — в логе появится:

```
WARN  Tightened permissions of /config/users.json from rw-r--r-- to rw------- :
      the file holds password hashes and was readable beyond its owner
```

Каталог, если приложение создаёт его само, получает `rwx------`. **Существующий каталог не
трогается** — в Docker это общий том `/config` со `storages.json`, `config.json` и spill-буфером.

Права `storages.json` приложение не меняет — задайте их вручную:

```bash
# Установить владельца
chown root:root users.json storages.json .storages.key

# Ограничить права доступа
chmod 600 storages.json
```

> **Однонодовая установка.** Файл учётных данных рассчитан на один процесс: при старте
> подчищаются брошенные временные файлы `users*.tmp` старше 10 минут, и общий каталог на два
> экземпляра приложения не поддерживается.

### Reverse Proxy с HTTPS

**nginx:**

```nginx
server {
    listen 443 ssl;
    server_name exporter.example.com;

    ssl_certificate /etc/ssl/certs/exporter.crt;
    ssl_certificate_key /etc/ssl/private/exporter.key;

    location / {
        proxy_pass http://localhost:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

---

## Устранение неполадок

### Забыли пароль администратора

1. Остановите приложение
2. Сгенерируйте новый BCrypt хеш для нового пароля
3. Отредактируйте `users.json`, заменив значение поля `password`
4. Запустите приложение

### Пользователь заблокирован

Если пользователь отключён (`enabled: false`), администратор может его разблокировать:

```bash
curl -u admin:password -X PUT \
  -H "Content-Type: application/json" \
  -d '{"enabled": true}' \
  http://localhost:8080/api/admin/users/blocked-user
```

### Ошибка "Невозможно удалить последнего администратора"

Создайте второго администратора перед удалением текущего:

```bash
# Создать нового админа
curl -u admin:password -X POST \
  -H "Content-Type: application/json" \
  -d '{"username": "admin2", "password": "password", "role": "ADMIN"}' \
  http://localhost:8080/api/admin/users

# Теперь можно удалить первого
curl -u admin2:password -X DELETE \
  http://localhost:8080/api/admin/users/admin
```

---

## См. также

- [Руководство по конфигурации](CONFIGURATION.md)
- [REST API Reference](API.md)
