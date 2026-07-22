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
- **SameSite=Lax cookies** — сессионная cookie не отправляется браузером при cross-site POST-запросах (`server.servlet.session.cookie.same-site=lax`).
- **CORS-политика** — ограничивает разрешённые источники.

> **Внимание:** Запросы **без** заголовков `Origin` и `Referer` проходят валидацию `OriginValidationFilter` намеренно — это нужно для API-first клиентов (`curl`, Postman, server-to-server), которые не отправляют эти заголовки. Защита таких запросов обеспечивается HTTP Basic-аутентификацией.

---

## Ограничение частоты запросов (Rate Limiting)

`RateLimitFilter` реализует ограничение частоты запросов по IP-адресу клиента на базе библиотеки Bucket4j (алгоритм token bucket). Для каждого уникального IP создаётся собственный «ведро» токенов, хранящееся в кеше Caffeine.

- При превышении лимита возвращается HTTP **429 Too Many Requests** с телом JSON и заголовком `X-Rate-Limit-Retry-After-Seconds`. Для успешных запросов добавляется заголовок `X-Rate-Limit-Remaining`.
- При внутренней ошибке фильтра действует политика **fail-open** (запрос пропускается), чтобы не блокировать легитимный трафик.
- Метрики Micrometer: `onec.log.ratelimit.cache.size`, `onec.log.ratelimit.rejected`.

> **Важно:** Rate limiting по умолчанию **ОТКЛЮЧЁН** (`enabled=false`). Включите его в production, особенно если приложение доступно из недоверенной сети.

### Конфигурация (`onec.log.rate-limit.*`)

| Параметр | По умолчанию | Описание |
|----------|--------------|----------|
| `enabled` | `false` | Включение/отключение rate limiting |
| `capacity` | `100` | Ёмкость «ведра» (макс. число токенов) |
| `refill-tokens` | `100` | Сколько токенов восполняется за период |
| `refill-period` | `1m` | Период восполнения токенов |
| `cache-max-size` | `10000` | Макс. число IP-«вёдер» в кеше Caffeine |
| `cache-expire-after-access` | `10m` | Время жизни записи кеша после последнего доступа |

---

## Эндпоинты Actuator

`SecurityConfig.java` предоставляет **публичный доступ без аутентификации** (`permitAll()`) к следующим эндпоинтам:

- `/actuator/health/**`
- `/actuator/info`
- `/actuator/prometheus`

> **Внимание:** `/actuator/prometheus` доступен **без аутентификации**. Метрики Prometheus могут раскрывать внутреннюю информацию о системе (имена хостов, объёмы трафика, конфигурацию). В production обязательно ограничьте доступ к `/actuator/prometheus` на уровне сети — через firewall, reverse proxy (например, разрешив доступ только с хоста Prometheus) или отдельный management-порт.

Детализация health-эндпоинта защищена: `management.endpoint.health.show-details=when_authorized` — подробности показываются только аутентифицированным пользователям, анонимным клиентам возвращается лишь общий статус `UP`/`DOWN`.

---

## Рекомендации по безопасности

### Production-развёртывание

1. **Смените пароль по умолчанию** сразу после первого запуска
2. **Используйте HTTPS** — настройте SSL/TLS через reverse proxy (nginx, Traefik)
3. **Ограничьте доступ** к файлам `users.json`, `storages.json` и `.storages.key` (chmod 600)
4. **Используйте сильные пароли** (минимум 12 символов, смешанные регистры, цифры)
5. **Регулярно ротируйте** пароли администраторов
6. **Резервное копирование:** при бэкапе `storages.json` обязательно копируйте и `.storages.key`
7. **Ограничьте `/actuator/prometheus`** на уровне сети — эндпоинт доступен без аутентификации
8. **Включите rate limiting** (`onec.log.rate-limit.enabled=true`) для защиты от перебора паролей и DDoS

### Защита файлов

```bash
# Установить владельца
chown root:root users.json storages.json .storages.key

# Ограничить права доступа
chmod 600 users.json storages.json .storages.key
```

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
