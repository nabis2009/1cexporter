# Runbooks — 1cexporter alerts

Инструкции реагирования на алерты из
[`dev/prometheus/rules-onec-log.yml`](../dev/prometheus/rules-onec-log.yml).

Каждый runbook содержит:
- **Severity** — приоритет
- **Что случилось** — короткое объяснение
- **Симптомы в Grafana** — какую панель дашборда `1c-exporter-perf` открыть
- **Проверка** — команды для быстрой диагностики
- **Действия** — митигация и long-term fix
- **Rollback** — revert коммита, если регрессия подтверждена

---

## OnecLogSpillStarted

**Severity:** warning
**Что случилось:** Primary storage backend стал недоступен, события пишутся в disk spill буфер.
**Симптомы в Grafana:** Spill Events (rate) — ненулевой рост `onec_log_events_spilled_total`.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E 'onec_log_events_spilled|circuit_breaker_state'
```
Если `onec_log_circuit_breaker_state{name="<storage>-storage"} > 0` — CB OPEN/HALF_OPEN, backend реально недоступен.

**Действия:**
1. Проверить доступность backend (ClickHouse/ES/Loki/etc) по health-URL.
2. Убедиться, что spill буфер смонтирован как persistent volume (`onec.log.spill.directory` != tmpfs в production).
3. Если backend восстановлен — SpillReplayService (интервал `onec.log.spill.replay-interval-seconds`) сам слил backlog, алерт погаснет.

**Rollback:** не требуется.

---

## OnecLogSpillBacklogGrowing

**Severity:** warning
**Что случилось:** Pending spill bytes растут >15 мин, replay не справляется с объёмом поступающих событий.
**Симптомы в Grafana:** Spill Backlog Growth (bytes/sec) — стабильно положительный тренд; Spill Pending Files / Bytes растёт.

**Проверка:**
```bash
# текущий размер backlog
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep onec_log_spill_pending_bytes
# скорость replay
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep onec_log_events_spill_replayed
```

**Действия:**
1. Уменьшить интервал replay: `onec.log.spill.replay-interval-seconds` с 30 → 10.
2. Увеличить параллелизм записи в primary: `onec.log.writing-max-dop`.
3. Если backend стабилен, но медленный — увеличить `onec.log.spill.max-size-mb`, чтобы купить время.

**Rollback:** не требуется.

---

## OnecLogSpillBufferFull

**Severity:** critical
**Что случилось:** Spill-буфер достиг `max-size-mb`, новые события **теряются** (DROPPED).
**Симптомы в Grafana:** Spill Events (rate) — рост dropped counter; Evicted Spill Files by Reason = `size`.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E 'spill_buffer_full|events_spill_dropped'
du -sh $(grep spill-directory application.yml | awk '{print $2}')
```

**Действия:**
1. Срочно: увеличить `onec.log.spill.max-size-mb` в runtime-конфиге и перезапустить rolling.
2. Срочно: ускорить replay (`onec.log.spill.replay-interval-seconds` → 5-10).
3. Если backend умер надолго — переключить на резервный через `storages.json`.
4. Post-mortem: оценить запас по disk capacity, возможно пересмотреть `max-size-mb` на постоянно.

**Rollback:** не требуется (функциональность spill предшествует этому MR).

---

## OnecLogSpillReplayFailure

**Severity:** warning
**Что случилось:** Pending spill-файлы есть, но rate replayed_total = 0 в течение 10 мин.
**Симптомы в Grafana:** Spill Events (rate) — replayed flat at 0; Spill Pending Files / Bytes > 0.

**Проверка:**
```bash
# логи SpillReplayService
journalctl -u 1cexporter -n 200 | grep -i "SpillReplayService\|replay"
# circuit breaker состояние
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep circuit_breaker_state
```
Типовые причины: CB всё ещё OPEN; файлы повреждены (parse errors в логе); права на директорию.

**Действия:**
1. Если CB OPEN — см. runbook для storage (проверить backend).
2. Если ошибки парсинга — собрать sample файла, проверить совместимость версий формата.
3. Проверить права: process owner `onec` (uid 1001 в Docker) должен иметь rw на spill-директорию.

**Rollback:** не требуется.

---

## OnecLogSpillReplaySlow

**Severity:** warning
**Что случилось:** p95 latency проигрывания одного spill-файла > 5 сек.
**Симптомы в Grafana:** Spill Replay Latency (p50/p95/p99) — p95 линия выше 5s.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep onec_log_spill_replay_duration_seconds_bucket | head -20
```
Если p99 >> p95 — это одиночные "крупные" файлы; если p50 тоже растёт — деградация backend.

**Действия:**
1. Проверить load на primary storage (CPU/memory/IO на backend-стороне).
2. Рассмотреть уменьшение размера spill-файла (в будущей версии — параметр rolling).
3. Если проблема устойчива и совпадает по времени с добавлением spill-метрик — проверить cost recording rules.

**Rollback:** не требуется. Функциональность replay существовала до MR; только наблюдаемость новая.

---

## OnecLogMetricsCardinalityOverflow

**Severity:** warning
**Что случилось:** Число tracked exporter names достигло лимита. Новые экспортёры агрегируются под тегом `_overflow`.
**Симптомы в Grafana:** Tracked Exporter Cardinality — красный (≥50 по умолчанию).

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep 'exporter="_overflow"'
# сколько имён реально активно
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  awk -F'[{}]' '/onec_log_events_exported/{print $2}' | \
  grep -oP 'exporter="[^"]+"' | sort -u | wc -l
```

**Действия:**
1. Если экспортёров действительно много и все нужны — увеличить лимит:
   ```yaml
   onec:
     log:
       metrics:
         max-tracked-exporters: 200
   ```
2. Если экспортёры создаются динамически (например, per-database) и большинство короткоживущие — оставить default и мониторить `onec_log:overflow_ratio`.

**Rollback:** не требуется.

---

## OnecLogCircuitBreakerMeterLeak

**Severity:** critical
**Что случилось:** Для одного CB (`name`) в Prometheus присутствуют >1 серий `onec_log_circuit_breaker_state`. Это указывает на утечку Micrometer meters — `CircuitBreaker.close()` не удалил старые при пересоздании storage.
**Симптомы в Grafana:** Circuit Breaker State Transitions — скачки без видимой причины; количество уникальных рядов gauge растёт при каждом reconnect.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep 'onec_log_circuit_breaker_state{' | \
  awk -F'name="' '{print $2}' | awk -F'"' '{print $1}' | \
  sort | uniq -c | sort -rn | head
# Здоровье: все counts = 1.
```

**Действия (немедленные):**
1. Rolling restart приложения очистит `MeterRegistry` → дубликаты исчезнут.
2. Если после restart алерт возвращается — регрессия подтверждена.

**Действия (long-term):**
1. Проверить в логах наличие stack trace из `CircuitBreaker.close()` с исключением.
2. Проверить что `ClickHouseStorage.close()` / `LogstashStorage.close()` действительно пропагируют `circuitBreaker.close()` (см. MR !25).

**Rollback:**
```bash
git revert f55a756b   # "fix(exporter): cleanup CircuitBreaker metrics on storage close"
```
После revert старое поведение: метрики накапливались без `remove()`, но это лучше чем incorrect cleanup под race condition. Потребуется restart после rollback.

---

## OnecLogThreadStarvation

**Severity:** warning
**Что случилось:** Producer блокируется на полной очереди с высоким rate, но writers почти не экспортируют события. Симптом virtual-thread pinning.
**Симптомы в Grafana:** Queue Blocked (rate) высокий; Events Exported (rate) низкий; CPU usage близко к 100%.

**Проверка:**
```bash
# JFR запись 60 секунд
jcmd <pid> JFR.start duration=60s filename=/tmp/starvation.jfr \
  settings=/usr/lib/jvm/java-25/lib/jfr/profile.jfc
# После окончания
jfr print --events jdk.VirtualThreadPinned /tmp/starvation.jfr | \
  grep -B2 -A5 'com.onec.log.exporter.logstash'
```

**Действия:**
1. Если pinning события показывают frame в `com.onec.log.exporter.logstash.*` — регрессия по виртуальным потокам.
2. Проверить: нет ли остаточных `synchronized` блоков (должны быть заменены на `ReentrantLock` в MR !25).
3. Временно: увеличить `onec.log.writing-max-dop` для компенсации.

**Rollback:**
```bash
git revert d7fc7e59   # "refactor(exporter): replace synchronized with ReentrantLock in LogstashStorage"
```
Пояснение: если ReentrantLock даёт хуже throughput чем `synchronized` при конкретном паттерне нагрузки, откат вернёт старое поведение. Pinning будет, но throughput может быть лучше в zero-contention сценариях.

---

## ClickHouse cursor table migration

**Симптом:** в логах при старте экспортера:

```
Cursor table <db>.EventLogCursors uses legacy engine ReplacingMergeTree(Updated); ...
Migrate it to ReplacingMergeTree(Id) — see docs/RUNBOOKS.md, 'ClickHouse cursor table migration'.
```

**Причина.** Курсорная таблица создана старой версией с `ENGINE = ReplacingMergeTree(Updated)`,
где версия строки — wall-clock `DateTime` секундной гранулярности. Новые версии версионируют
курсор по монотонному `Id` события (`ReplacingMergeTree(Id)`); `CREATE TABLE IF NOT EXISTS`
существующую таблицу не меняет.

**Риск.** Низкий: при совпадении `Updated` в пределах одной секунды `FINAL` может оставить
чуть более старую позицию → после рестарта небольшие дубликаты. Потери данных нет —
экспортер персистит только gap-free watermark, поэтому более старый курсор всегда безопасен.

**Миграция** (таблица содержит одну логическую строку; выполняется на работающем ClickHouse,
экспортер на время миграции остановить):

```sql
-- 1. Новая таблица с правильным версионированием (схема 2.5 со StorageQualifier)
CREATE TABLE <db>.EventLogCursors_new (
    LockChar LowCardinality(String) DEFAULT 'X',
    StorageQualifier LowCardinality(String) DEFAULT '',
    FileName String,
    EndPosition Int64,
    LgfEndPosition Int64,
    Id Int64,
    Updated DateTime DEFAULT now()
) ENGINE = ReplacingMergeTree(Id) ORDER BY (LockChar, StorageQualifier);

-- 2. Перенос актуальной позиции (максимальный Id — корректный выбор независимо от движка).
--    Если legacy-таблица 2.4 ещё без StorageQualifier — подставьте qualifier явным литералом
--    (см. раздел «Апгрейд 2.4 → 2.5») вместо столбца StorageQualifier.
INSERT INTO <db>.EventLogCursors_new
SELECT LockChar, StorageQualifier, FileName, EndPosition, LgfEndPosition, Id, Updated
FROM <db>.EventLogCursors FINAL
ORDER BY Id DESC LIMIT 1;

-- 3. Атомарная подмена (database engine = Atomic, по умолчанию начиная с ClickHouse 20.10)
EXCHANGE TABLES <db>.EventLogCursors_new AND <db>.EventLogCursors;

-- 4. Проверка и удаление legacy-таблицы
SELECT engine_full FROM system.tables WHERE database = '<db>' AND name = 'EventLogCursors';
SELECT * FROM <db>.EventLogCursors FINAL;
DROP TABLE <db>.EventLogCursors_new;
```

После запуска экспортера предупреждение в логах исчезает.

---

## Метрика lost: безвозвратная потеря, не дубликаты

**Симптом:** ненулевой `onec_log_events_lost_total`.

**Что означает.** В отличие от `spilled` (события сохранены на диск и будут проиграны
повторно) и от ситуации со старым курсором (после рестарта возможны дубликаты, но не
потери), метрика `lost` — это **безвозвратная потеря событий**. Так помечаются батчи,
которые не удалось ни записать в primary storage, ни сохранить в spill-буфер:

- терминальный сбой записи при недоступном/переполненном spill-буфере
  (`OnecLogSpillBufferFull`, non-retriable ошибка storage);
- события, отброшенные на shutdown, когда курсор **не** персистится (writer не реализует
  `EventLogPositionWriter`) — перечитать их будет нечем;
- запись в **уже закрытый** spill-буфер: отказ хранилища пришёл после того, как экспортёр закрыл
  spill. Ищется по строке
  `Spill buffer already closed — N items lost (storage failure: ...)`.
  До 2.8.x эта ситуация вообще не учитывалась и в логе выглядела иначе — по двум WARN из retry-слоя
  `Operation failed (attempt N/3), retrying in ...ms: DiskSpillWriter is already closed`, без числа
  событий; при разборе инцидента на старой версии искать надо именно их.

  С 2.8.x это **больше не типичный** исход forced-shutdown: `close()` держит буфер открытым, пока
  записи в полёте не завершатся (`onec.log.spill.close-drain-timeout-ms`), и брошенный на дедлайне
  батч обычно успевает лечь на диск. Ситуация осталась для двух случаев — бюджет дренажа истёк
  (см. `onec_log_spill_drain_timeout_total` ниже) либо запись стартовала уже после дренажа.

**Кто её инкрементирует.** Ровно два места: `EventLogExporter` и `FallbackEventLogWriter`.
Хранилища исход не учитывают — исключение, которое они бросают, обычно retriable, то есть
батч уходит в spill и будет доставлен. До версии 2.7.1 `LogstashStorage` и HTTP-база
(Loki/Alloy/VictoriaLogs) считали потерю сами: при включённом spill это давало **ложный**
`lost` ровно в том сценарии, ради которого spill и существует, а при выключенном — кратный
учёт (по одному инкременту на каждую внешнюю retry-попытку). После обновления значение
счётчика **снижается**; пороги алертов, откалиброванные на завышенных числах, стоит
пересмотреть.

**Единица учёта** — батч экспортёра, а не под-батч хранилища. `LogstashStorage` шлёт
под-батчи по индексам последовательно, поэтому при сбое на третьем первые два уже
доставлены, а экспортёр заспиллит и переотправит весь батч. Дубликаты штатны
(at-least-once).

**Отдельно: `onec_log_events_discarded_total`.** События, отброшенные до того, как им был
назначен dispatch-номер, попадают сюда, а не в `lost`: watermark за них не двигался, поэтому
при живом курсоре они будут перечитаны после рестарта. Тег `reason` различает `shutdown`
(остаток очереди) и `queue_full_on_cancel` (продюсер не смог положить событие в полную
очередь при отмене).

> `discarded` — **не** гарантия доставки. Если 1С успела ротировать `.lgp` до рестарта,
> reader откатится на новую позицию и эти события всё-таки потеряются.

**Остаточное завышение `lost` при forced-shutdown.** Батч, который не уложился в
`shutdown.force-timeout-sec`, для честно асинхронных хранилищ (ClickHouse, ES/OS) считается
потерянным, хотя запись может завершиться успешно уже после этого: отменять её нельзя —
`CompletableFuture.cancel` не прерывает выполняющуюся задачу, так что отмена сделала бы
метрику неверной в другую сторону. Завышение здесь безопаснее: оно даёт алерт, а не тишину.

Тот же эффект даёт и «запись в закрытый spill-буфер» выше, когда она приходит по брошенному на
дедлайне батчу: watermark за него **не** подтверждён (см. исключение ниже), то есть события будут
перечитаны после рестарта, а `lost` уже посчитан. Различить два случая по метрике нельзя — при
включённом spill декоратор не знает, дождался его экспортёр или ушёл по таймауту, — поэтому
выбран пессимистичный учёт. Коррелировать с `Cursor watermark for <destination> stopped at ...`
в том же окне: наличие этой строки означает, что часть `lost` вернётся перечитыванием.

**`onec_log_spill_drain_timeout_total` — буфер взведён поверх живых записей.** С 2.8.x
`FallbackEventLogWriter.close()` перед закрытием spill-буфера ждёт записи, уже отданные хранилищу: их
`exceptionally`-стадия срабатывает когда угодно позже, и до закрытия буфера батч ещё можно спасти на
диск. Счётчик инкрементируется, когда буфер закрывается, а записи всё ещё в полёте, — по всем трём
причинам сразу, потому что последствие одно и то же:

| Причина | Строка в логе |
| :--- | :--- |
| ожидание истекло | `Closing the spill buffer for <dst> with N write(s) still in flight after Mms` |
| бюджета не было вовсе | `Skipping the in-flight drain for <dst> with N write(s) still in flight` |
| остановку прервали | `Interrupted while draining N in-flight write(s) for <dst>` |

Обратное неверно: истёкший бюджет **без** записей в полёте — здоровая остановка за медленным
`SpillReplayService.close()`. Она молчит и счётчик не двигает; иначе строка, которая действительно
важна, тонула бы в шуме.

> **Единица — событие таймаута, не объём.** Один инкремент на каждое закрытие, сколько бы записей ни
> осталось: декоратор считает **батчи**, а сколько в них событий — на этом уровне неизвестно. Сравнивать
> этот счётчик с `events_lost` (события) бессмысленно. Величину потери показывает `lost` в том же окне,
> число незавершённых записей — WARN
> `Closing the spill buffer for <destination> with N write(s) still in flight after Mms`.

Ненулевое значение — сигнал, что бюджет мал для этого бэкенда: поднять
`onec.log.spill.close-drain-timeout-ms`. Но если в WARN есть пометка `(cut short by the Nms close budget)`
или это строка `Skipping ...`, поднимать надо не его, а `onec.log.shutdown.*`: дренаж тратит **общий**
бюджет остановки, а не свой, и его съел кто-то раньше по цепочке — обычно `SpillReplayService.close()`.

**Почему перезапуск их НЕ перечитает.** Экспортер версионирует курсор по gap-free
watermark: подтверждение батча (успех, spill или потеря) продвигает watermark по
непрерывному префиксу. Это осознанный размен — при терминальном сбое watermark
проходит **над** потерянным батчем, чтобы курсор оставался непрерывным (иначе он
застрял бы навсегда). Следствие: потерянные события не остаются «позади» курсора и
после рестарта не перечитываются.

Исключение — батч, брошенный на дедлайне forced-shutdown при включённом spill: его судьба
на тот момент неизвестна, поэтому watermark **не** подтверждается и курсор останавливается
перед ним. В логе это видно как `Cursor watermark for <destination> stopped at <position>
with N unconfirmed batch(es)`. События будут перечитаны на рестарте; если декоратор успел
заспиллить их, replay доставит их повторно — дубликаты штатны.

С 2.8.x «успел заспиллить» стало нормой, а не везением: `close()` дожидается таких записей. Но
заспиллено это уже после остановки реплей-сервиса, поэтому в **текущем** запуске файл не проигрывается —
его подхватит следующий старт (`Found N pending spill files ... from previous run`). Итог тот же:
события перечитываются от неподвинутого курсора и приезжают ещё раз из replay. Дубликаты — сознательная
цена за отсутствие потери.

**Действия:**
1. Коррелировать всплеск `lost` по времени с `OnecLogSpillBufferFull` / circuit breaker
   OPEN / ошибками storage — это первопричина.
2. Включить/расширить spill-буфер (`onec.log.spill.enabled=true`,
   увеличить `onec.log.spill.max-size-mb`), чтобы будущие сбои уходили в `spilled`,
   а не в `lost`.
3. Post-mortem: объём потерь = значение счётчика; восстановление из исходных `.lgp`
   возможно только ручным реэкспортом с более ранней позиции.

---

## Апгрейд 2.7 → 2.8: security hardening сервера и поведение настроек

**Кого касается:** и тех, кто обновляется с 2.7.x, и тех, кто уже работает на ранних
`2.8.0-beta.N` — правки выходят внутри ветки 2.8.0, поэтому «я уже на 2.8» не означает
«меня не касается».

Ниже — изменения дефолтов, которые видны снаружи. Каждое можно вернуть настройкой, но по
умолчанию поведение меняется.

### 1. Сессионная cookie помечена `Secure` — вход по `http://` перестаёт работать

`server.servlet.session.cookie.secure` теперь `true`. Браузер не сохраняет такую cookie,
полученную по открытому HTTP, поэтому после логина пользователя молча возвращает на форму
входа: сессия создалась на сервере, но клиент её не хранит.

**Кого это ломает:** установки, где UI открывают напрямую по `http://host:8080` без
TLS-терминатора. Установки за HTTPS-прокси не затронуты — там это и есть желаемое поведение.

**Диагностика:** в ответе на `POST /login` присутствует `Set-Cookie: JSESSIONID=...; Secure`,
а следующий запрос приходит без `Cookie` — в браузере вкладка Network показывает вход по кругу.

**Обход для локальной работы без TLS:**

```bash
# systemd / bare-metal
SERVER_SERVLET_SESSION_COOKIE_SECURE=false

# docker compose — раскомментировать в compose.yaml / compose.hub.yaml
# environment:
#   SERVER_SERVLET_SESSION_COOKIE_SECURE: "false"
```

Рекомендуемое решение — не выключать флаг, а поставить перед приложением reverse proxy с
HTTPS (см. [SECURITY.md](SECURITY.md#reverse-proxy-с-https)).

### 2. Крайний левый элемент `X-Forwarded-For` больше не берётся

Касается только установок с `onec.log.server.trust-forwarded-headers=true`.

Раньше клиентским IP считался **первый** элемент `X-Forwarded-For` — то есть значение, которое
целиком прислал клиент. Теперь цепочка обходится справа налево: пропускаются адреса из
`onec.log.server.trusted-proxies`, первым недоверенным считается клиент. Пустой список
`trusted-proxies` означает модель «один прокси» — берётся крайний правый элемент.

**Что увидите:** при нескольких прокси в цепочке и незаданном `trusted-proxies` в аудите вместо
адреса клиента появится адрес ближайшего к приложению прокси.

**Что сделать:** перечислить свои прокси —

```properties
onec.log.server.trusted-proxies=10.0.0.0/8,192.168.0.0/16
```

Некорректный CIDR роняет старт намеренно: молчаливое «ничего не доверено» означало бы, что все
клиенты схлопнулись в один адрес, и по логам это не отличить от нормы.

Подробности разбора цепочки —
[CONFIGURATION.md](CONFIGURATION.md#определение-клиентского-ip-за-обратным-прокси).

### 3. Скрейп Prometheus требует учётных данных

`/actuator/prometheus` больше не отдаётся анониму: эндпоинт требует роли **ADMIN**. Метрики
раскрывают внутреннюю топологию — имена информационных баз и БД, пути, размеры очередей,
состояния circuit breaker.

**Что увидите:** таргет `1cexporter` в Prometheus переходит в `DOWN` с `401 Unauthorized`.
Молча — приложение при этом полностью работоспособно.

**Что сделать** — добавить `basic_auth` в конфигурацию скрейпа. Пароль через файл, а не через
переменную: Prometheus не раскрывает `${VAR}` в конфиге, подставленная строка уехала бы
литералом и дала бы тот же 401, но уже без очевидной причины.

```yaml
scrape_configs:
  - job_name: "1cexporter"
    metrics_path: "/actuator/prometheus"
    basic_auth:
      username: metrics-reader
      password_file: /etc/prometheus/scrape_password
```

Заведите отдельную учётную запись с ролью ADMIN — использовать основного администратора для
скрейпа не нужно.

`/actuator/health` (включая `liveness` и `readiness`) остаётся открытым: пробы Docker и
Kubernetes ходят без учётных данных. `/actuator/info` и `/actuator/metrics` требуют
аутентификации — UI читает их по сессии пользователя.

### 4. Учётная запись блокируется после 5 неудачных входов

Блокировка включена **по умолчанию** (`onec.log.security.lockout.enabled=true`): 5 неудач в
пределах 15 минут → учётная запись отклоняется 15 минут, даже с верным паролем.

**Что увидите:** пользователь получает 401 с правильным паролем; в логе —
`Account admin locked until ...`, в аудите — `action=ACCOUNT_LOCKED`; счётчик
`onec_log_auth_lockouts_total` растёт.

**Настройка порогов:**

```properties
onec.log.security.lockout.max-attempts=5
onec.log.security.lockout.window=15m
onec.log.security.lockout.lockout-duration=15m
# полностью отключить (не рекомендуется — останется только опциональный per-IP лимит):
# onec.log.security.lockout.enabled=false
```

### 5. `onec.log.scheduler-parallelism` из файла конфигурации начинает действовать

Единственный пункт раздела, не относящийся к security. До 2.8 обработчик окружения отрабатывал
раньше загрузки файлов конфигурации, поэтому значение из `application.yml` /
`application.properties` **молча игнорировалось** — работали только `-D`, переменные окружения и
командная строка. Теперь читаются и файлы.

**Кого касается:** тех, у кого настройка лежит в файле. Если там `onec.log.scheduler-parallelism: 1`,
после обновления JVM получит **один** carrier thread — при I/O-bound экспорте на виртуальных потоках
это заметная деградация с неочевидной причиной.

**Что увидите:** при значении меньше количества доступных процессоров — WARN на старте с явным
указанием, что свойство теперь читается из файлов конфигурации. Предупреждение миграционное и будет
убрано в 2.9 (парно с `TODO(2.9)` в коде).

**Перед обновлением:** проверьте значение в своих файлах конфигурации.

```bash
grep -rn "scheduler-parallelism" /path/to/config/
```

Оставить прежнее поведение (значение из файла не применяется) нельзя — это и было дефектом; чтобы
вернуть JVM-дефолт, закомментируйте строку.

**Невалидное значение** (не целое, меньше 1 или больше 32767) в файле **не роняет старт** в 2.8:
пишется WARN с указанием значения и источника, применяется JVM-дефолт. Верхняя граница — предел
планировщика виртуальных потоков (`ForkJoinPool.MAX_CAP`); раньше значение вроде `100000` в файле было
безвредно, потому что не читалось вовсе, а теперь дошло бы до JVM и убило подсистему виртуальных потоков
при первом же использовании (`ExceptionInInitializerError`, далее `NoClassDefFoundError`). Из `-D`/env/CLI такое значение по-прежнему
приводит к отказу старта — для этих источников поведение не менялось. С 2.9 отказ станет строгим
везде, поэтому опечатки лучше исправить сейчас.

### 6. `onec.log.reading-timeout` наконец действует в секундах, как задокументирован

Настройка всегда описывалась как «тайм-аут чтения **в секундах**», но до 2.8 значение уходило в
читатель без пересчёта и трактовалось там как **миллисекунды**. При дефолтном `reading-timeout: 5`
читатель в live-режиме ждал новых событий 5 **мс** вместо 5 **с**.

**Что изменится:** пауза перед тем, как экспортёр сочтёт себя догнавшим живой хвост, вырастает
до заданного значения — при дефолте с 5 мс до 5 с. Значение из конфигурации при этом не меняется:
чинится трактовка, а не настройка.

**На что это влияет:**

- **Отзывчивость на остановку не меняется.** Ожидание опрашивает токен отмены слайсами по 500 мс
  и прерывается сигналом от watcher'а при появлении новых событий, поэтому реакция на остановку
  и на новые данные остаётся прежней.
- **Слот `max-concurrent-exporters` удерживается дольше на переходе в простой** — один раз, до
  5 с. Дальше ожидание идёт уже без слота, то есть постоянной оккупации не возникает. Если
  информационных баз много, все они «тихие», а `max-concurrent-exporters` мал, ротация слотов
  станет заметно медленнее: уменьшите `reading-timeout` либо увеличьте
  `onec.log.exporter.max-concurrent-exporters`.
- **Нагрузка на диск снижается**: раньше цикл перечитывал каталог фактически без пауз.

**Что сделать:** ничего, если `reading-timeout` не выставлялся явно. Если выставлялся —
перечитайте значение как секунды: `reading-timeout: 30` теперь действительно 30 секунд, а не
30 миллисекунд.

---

## Учётная запись заблокирована подбором

**Симптом:** администратор не может войти с верным паролем, в логе `Account <имя> locked until ...`.

Механизм по построению позволяет анониму заблокировать известную учётную запись: это цена отказа
от неограниченного подбора пароля. Варианты действий:

1. **Подождать** `lockout-duration` (по умолчанию 15 минут) — блокировка снимется сама.
2. **Перезапустить приложение** — состояние блокировок хранится в памяти и не переживает
   рестарт. Это самый быстрый путь, если администратор заблокирован, а ждать нельзя.
3. **Войти под другой учётной записью с ролью ADMIN** — блокировка ведётся по имени
   пользователя, остальные аккаунты работают.

Отдельного API разблокировки нет намеренно: он сам стал бы объектом атаки, а любой сценарий
восстановления закрывается тремя пунктами выше.

**Профилактика:** если блокировки повторяются, значит кто-то целенаправленно перебирает пароль.
Смотрите `clientIp` в аудит-записях `ACCOUNT_LOCKED` и включите rate limiting
(`onec.log.rate-limit.enabled=true`), чтобы отсечь источник раньше.

---

## Апгрейд 2.4 → 2.5: изоляция экспортёров и RPO-safe spill

**Когда применять:** обновление работающей инсталляции с 2.4.x на 2.5.x. Конфигурация
обратно-совместима — простой апгрейд бинаря без правки `application.yml` корректен; ниже —
что проверить и какие точки внимания.

**Что происходит автоматически:**

1. **Курсоры OpenSearch/Elasticsearch** — мигрируют прозрачно. Экспортёр получает
   `storageQualifier` и читает новый курсор `<index>__<qualifier>`; при его отсутствии
   делает fallback на legacy-документ `_id=current_position` (2.4) → продолжает с
   сохранённой позиции, **не перечитывая журнал с нуля**. После первого сохранения
   экспортёр владеет qualifier-курсором.
2. **Cursor-файлы Loki/Alloy/VictoriaLogs/File/Logstash** — legacy-файл с именем по
   `storageId` (`<prefix>-cursor-<db>-<storageId>.json`) один раз **копируется** в имя по
   `storageQualifier`. Копия (не перемещение): если две ИБ ранее делили один файл, обе
   продолжат с последней позиции. В логах: `Migrated legacy cursor file ... -> ...`.
3. **Spill включается по умолчанию** для удалённых бэкендов в режиме сервера. Для `File`
   spill жёстко отключён. Убедитесь, что `onec.log.spill.directory` указывает на
   **persistent volume** (иначе RPO-гарантия теряется при перезагрузке контейнера).

**Точки внимания:**

- **ClickHouse — миграция курсора НЕ поддержана.** Чтение фильтрует по `StorageQualifier`
  без отката на пустое значение, поэтому существующий 2.4-курсор не будет найден →
  **перечитывание журнала с начала** (at-least-once дубли). Если это неприемлемо —
  остановите экспортёр и вручную проставьте qualifier существующей строке курсора:
  ```sql
  -- узнать qualifier можно из лога старта экспортёра ("storageQualifier=...")
  INSERT INTO <db>.EventLogCursors
  SELECT LockChar, '<qualifier>' AS StorageQualifier, FileName, EndPosition, LgfEndPosition, Id, now()
  FROM <db>.EventLogCursors FINAL ORDER BY Id DESC LIMIT 1;
  ```
  (схему `EventLogCursors` 2.5 при пустой таблице создаёт сам экспортёр; см. также
  «ClickHouse cursor table migration» выше.)
- **`deterministic-ids=true` + общий индекс OS/ES.** Формат `_id` сменился на
  `<qualifier>_<fileName>_<endPosition>` → старые документы 2.4 не дедуплицируются с
  новыми. На стыке релизов примите дубли или выполните reindex (ниже).
- **Logstash index-изоляция** не включается апгрейдом (флаг `-Donec.log.logstash.append-qualifier-to-index`
  по умолчанию `false`). Курсорная изоляция Logstash работает всегда.

**Проверка после апгрейда:**
```bash
# курсор продолжился, а не сбросился (позиция близка к довертовой):
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E 'onec_log_events_read_total|onec_log_cursor_failures_total'
# spill не копит бесконечно (RPO-курсор не застрял):
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E 'onec_log_spill_pending_files'
```

---

## Reindex при смене формата `_id` (shared index OpenSearch/Elasticsearch)

**Когда применять:** только при `deterministic-ids=true` **и** общем индексе на несколько ИБ,
когда нужна непрерывная дедупликация документов 2.4 и 2.5 (формат `_id` изменился). Для
раздельных индексов на ИБ и при `deterministic-ids=false` reindex **не нужен**.

**Варианты:**

- **A. Принять дубли на стыке.** Простейший путь: на коротком окне перезаписи возможны
  дубли событий, попавших и в 2.4-, и в 2.5-формат `_id`. Подходит, если по этим полям не
  строится точный count.
- **B. Reindex в новый индекс** (без простоя источника). Создать новый индекс с актуальным
  маппингом/шаблоном и перелить старые документы, переписав `_id` в новый формат:
  ```json
  POST _reindex
  {
    "source": { "index": "<old-index>-*" },
    "dest":   { "index": "<new-index>", "op_type": "create" },
    "script": {
      "lang": "painless",
      "source": "ctx._id = params.qualifier + '_' + ctx._source.fileName + '_' + ctx._source.endPosition",
      "params": { "qualifier": "<storageQualifier>" }
    }
  }
  ```
  затем переключить чтение/дашборды на `<new-index>` и удалить старый после проверки.
  `<storageQualifier>` берётся из лога старта экспортёра соответствующей ИБ.

**Проверка:** `GET <new-index>/_count` совпадает с ожидаемым (без задвоений на стыке);
выборочный `GET <new-index>/_doc/<qualifier>_<file>_<pos>` находит документ.

### Reindex при включении `ru_msg`-анализатора (5.3)

С 2.5 авто-шаблон OS/ES задаёт русский анализатор `ru_msg` (lowercase + russian stop + russian stemmer) на
полях `data`/`dataPresentation`/`comment` и подполе `metadata.text`. **Анализатор поля нельзя изменить у
существующего индекса** (mapping иммутабелен) — он применяется только к **новым** индексам, создаваемым из
обновлённого шаблона. Чтобы морфологический поиск заработал по **историческим** данным — **обязателен
reindex** в новый индекс (вариант B выше): новый индекс наследует `ru_msg` из шаблона, документы
перельются с новым анализом. Без reindex старые индексы продолжают искать стандартным анализатором (точные
вхождения), новые — со словоформами. Reindex здесь обязателен, а не желателен.

> `refresh_interval` применяется только к **новым** индексам (через index template). Для
> уже созданных: `PUT /<index>/_settings { "index.refresh_interval": "30s" }`.

---

## RPO курсора при SIGKILL / аварийной остановке (8.1.3)

**Контекст.** Гарантия доставки — **at-least-once**. Durable-курсор продвигается только за данные,
подтверждённые хранилищем (RPO-safe spill, см. ARCHITECTURE). При **graceful**-остановке (SIGTERM →
`shutdownGracefulTimeoutSec`) экспортёр дренирует очередь (в хранилище или в spill) и сохраняет курсор —
потерь нет.

**Окно при SIGKILL / `kill -9` / падении узла.** Сохранение курсора асинхронно и коалесцирующе
(`CursorWatermarkPersister`); flush в HTTP/bulk-бэкендах идёт **после** успешной записи
(`...thenRun(flush)`). Между подтверждённой записью батча и фактическим durable-flush курсора есть
короткое окно. При SIGKILL в этом окне:
- **данные не теряются** — они уже записаны в хранилище;
- курсор может указывать на позицию **чуть раньше** последней записи → на рестарте эти батчи
  **перечитываются и пишутся повторно** (дубли). Для OS/ES при `deterministic-ids=true` дубли гасятся
  qualifier-`_id`; для ClickHouse/HTTP — at-least-once (дубли допустимы по контракту).
- Незаписанные на момент SIGKILL события (в очереди/in-flight) **не** были подтверждены курсором →
  перечитываются из источника (`.lgp` доступен) — потерь нет.

**Действия.**
1. Предпочитать **graceful** shutdown (SIGTERM + ожидание ≥ `shutdownGracefulTimeoutSec`); при включённом
   spill можно увеличить grace.
2. После аварийного рестарта — ожидать всплеск дублей на стыке (норма). Контроль: сравнить `events_read`
   до/после, при OS/ES — включить `deterministic-ids=true` для дедупликации.
3. `onec.log.spill.directory` — **persistent volume** (иначе spill теряется при гибели узла).

---

## Gap в File-хранилище после отключения питания

**Симптом.** В выгруженных файлах не хватает событий за интервал перед аварией, при этом курсор
указывает **за** этот интервал: реэкспорт с сохранённой позиции их не вернёт, а метрики молчат —
ни `lost`, ни `discarded` не двигались, потому что с точки зрения экспортёра запись прошла успешно.

**Причина.** До 2.8.x `FileStorage` писал через `Files.newBufferedWriter` — данные попадали в page
cache и на устройство их сбрасывала ОС когда сочтёт нужным. Курсор при этом пишется синхронно
(`RandomAccessFile("rwd")`). Spill для File-хранилища выключен намеренно (тот же диск), запасного
канала нет. При потере питания или панике ядра в этом окне события пропадали, а курсор их уже
«проехал». Обычный `kill` процесса такого эффекта не даёт — страницы принадлежат ОС.

**Что проверить в первую очередь.**
1. `onec.log.file.fsync`. Если стоит `false`, окно открыто сознательно — при старте это видно по
   строке `FileStorage durability is DISABLED (onec.log.file.fsync=false) for <directory>: ...`.
   Грепайте её в логе за время, предшествующее аварии: она печатается один раз на экспортёр.
2. Версия. До 2.8.x fsync не выполнялся вообще, независимо от настроек, — флага просто не было.

**Действия.**
1. Выставить `onec.log.file.fsync: true` (дефолт с 2.8.0). Цена — один fsync на батч; если она
   неприемлема по пропускной способности, оставить `false` осознанно и не считать File-хранилище
   RPO-safe: в этом режиме гарантия «событие на диске раньше, чем курсор за него» не действует.
2. Восстановление уже потерянного интервала — только ручным реэкспортом `.lgp` с более ранней
   позиции. Границу интервала брать по последнему событию, реально попавшему в файл, а не по курсору.
3. Для критичных к RPO инсталляций рассмотреть сетевой бэкенд со spill-буфером: у File-хранилища его
   не будет по определению — буфер разделил бы судьбу основного диска.

---

## Ротация `.lgp`: пропуск файла или потеря хвоста

**Симптом A — в логе WARN про пропущенный файл:**
`Skipping .lgp file 'X': it appeared after the export started, but its name sorts before the file being read ('Y')`.

Начиная с 2.8.x при живом reader'е следующий файл выбирается по **имени**, строго вперёд, а не по
`lastModified`. Так сделано намеренно: 1С дописывает в старый файл уже после создания нового, из-за
чего его `lastModified` обгоняет новый, и выбор по времени возвращал reader назад — файл открывался
заново с нулевого смещения и перечитывался целиком. Дубликаты получали новые возрастающие `id`,
поэтому страж монотонности курсора их не отсекал, а курсор прыгал назад по `(fileName, endPosition)`.

WARN срабатывает **только** для файла, *появившегося в каталоге после старта экспорта*: история,
которая уже лежала в папке (ретеншен, файлы до курсора), и файлы, дочитанные самим reader'ом,
пропускаются молча — это нормальное состояние, а не аномалия. Практически WARN означает одно: в
живой каталог положили `.lgp`, имя которого сортируется раньше читаемого сейчас — обычно
восстановленный из архива. Такой файл экспортировать надо отдельным прогоном (архивный режим на
копии каталога), а не подкладыванием в рабочий.

**Симптом B — WARN про принудительное переключение:**
`Old .lgp 'X' is still being written NNNms after 'Y' appeared; switching anyway (N event(s) drained)`.

При появлении нового файла старый **дочитывается** до чистого конца потока, и только потом
происходит переключение. Ограничение — `onec.log.rotation-drain-timeout-ms`
(env: `ONEC_LOG_ROTATION_DRAIN_TIMEOUT_MS`, по умолчанию 2000 мс): файл, который пишется
непрерывно, не должен блокировать ротацию навсегда. Строка означает, что дренаж не успел: события,
дописанные в старый файл после этого момента, действительно потеряны. Каждое такое переключение
инкрементирует счётчик `onec_log_reader_rotation_forced_total` (тег `file`) — на него стоит
настроить алерт вместо grep по логам.

Что проверить:
1. Не идёт ли в каталог посторонняя запись (сторонний процесс, копирование, антивирус) — 1С
   перестаёт писать в ротированный файл в течение секунд.
2. Не слишком ли мал таймаут для нагруженного диска. Поднимать `onec.log.rotation-drain-timeout-ms`
   стоит, если WARN повторяется на каждой ротации; при разовых срабатываниях объём потерь виден в
   `drained`-счётчике соседних строк.

Отдельно: `null` от reader'а **не** означает «файл закончился». Он же возвращается, когда 1С записала
событие наполовину — парсер в этот момент держит обрывок в буфере, а байтовая позиция уже равна
размеру файла. Поэтому дренаж ориентируется на предикат парсера, а не на сравнение позиции с
размером; при разборе инцидента это объясняет, почему reader «стоит» на файле, который выглядит
дочитанным.

---

## Публикация в GitHub: `github-sync` / `github-release`

Публичный репозиторий `nabis2009/1cexporter` — витрина: туда уходит **orphan-снимок**
(коммит без родителей), а не история GitLab. В истории лежат отозванные GitLab PAT
и API-ключи, поэтому обычное push-зеркало для этого проекта **запрещено** и удалено;
если оно снова появится в Settings → Repository → Mirroring repositories — его надо убрать.

### Job жёлтый (`allow_failure: exit_codes: [75]`)

Код `75` (EX_TEMPFAIL) означает временную сетевую проблему: недоступен
`api.github.com`/`uploads.github.com`, DNS, TLS или GitHub ответил 5xx.
**Уведомлений такое состояние не шлёт**, пайплайн зелёный — проверять глазами.

1. Открыть лог job'а, найти строку `curl network failure` или `GitHub 5xx`.
2. Проверить доступность: `curl -sS -o /dev/null -w '%{http_code}\n' https://api.github.com`.
3. Убедиться, что релиз не остался черновиком (см. ниже), и нажать **Retry**.
   Повтор безопасен: снимок идемпотентен, уже загруженные ассеты пропускаются.

### Релиз остался черновиком

Черновик **не виден** через `GET /releases/tags/{tag}` — только списком:

```bash
curl -sS -H "Authorization: Bearer $GH_RELEASE_TOKEN" \
     "https://api.github.com/repos/$GITHUB_REPO/releases?per_page=100" \
  | jq -r '.[] | select(.draft) | "\(.id)\t\(.tag_name)"'
```

Лечится повторным запуском job'а: он найдёт существующий черновик по тегу,
дозальёт недостающие ассеты и опубликует. Вручную удалять черновик не нужно.

### Упал на сверке SHA

```
FATAL: tag vX.Y.Z points to <sha>, expected snapshot <sha>
```

Почти всегда это **рассинхрон снимка, а не поломка скрипта**. Смотреть в первую очередь
`github-sync` и состояние `main` на GitHub, а не логику `github-release`. Типичные причины:
тег на GitHub был создан раньше вручную; в GitHub push'или мимо CI. Проверить:

```bash
git ls-remote --heads https://github.com/$GITHUB_REPO.git main
curl -sS https://api.github.com/repos/$GITHUB_REPO/git/ref/tags/vX.Y.Z | jq .object
```

Сверка стоит именно для этого: без неё `POST /releases` создал бы тег сам —
от вершины `main`, и релиз молча сел бы на чужой коммит.

### `push` отклоняется (non-fast-forward)

`main` на GitHub разошёлся с цепочкой снимков — кто-то push'ил туда напрямую.
`--force` в скрипте намеренно не используется, чтобы расхождение было замечено.
Решение: посмотреть, что за коммиты появились, и, если они не нужны, привести ветку
к последнему снимку осознанно и вручную.

### Проверка, что история не просочилась

Надёжнее по размеру, чем по `git log`:

```bash
curl -sS https://api.github.com/repos/$GITHUB_REPO | jq .size    # ~11 000 КБ, не 58 000

# rm перед clone: иначе повторный прогон упадёт на непустом каталоге
rm -rf /tmp/gh-check
git clone --quiet https://github.com/$GITHUB_REPO.git /tmp/gh-check
git -C /tmp/gh-check rev-list --count --all                      # = числу снимков
git -C /tmp/gh-check log --all -- .kilocode .gemini              # должно быть пусто
```

Если размер близок к 58 000 КБ — история уехала: репозиторий надо удалить,
пересоздать и считать все находившиеся в истории секреты скомпрометированными.

---

## Harbor: `412 Precondition Failed` при push образа

### Симптом

`build-push-app-image` падает на `docker push`, слои при этом уже залиты:

```
729cf82a15d0: Pushed
unknown: unexpected status from HEAD request to
  .../onec-log-server/manifests/beta: 412 Precondition Failed
```

### Причина

В проекте Harbor включено **Конфигурация → Безопасность развертывания → Cosign**
(«Разрешить развертывание только проверенных образов»). Content trust отдаёт 412
на манифест **неподписанного** артефакта, а `docker push` перед заливкой делает
`HEAD` по целевому тегу.

Если плавающий тег (`latest`, `beta`, `develop`) указывает на неподписанный
образ, получается дедлок: **неподписанный образ блокирует ровно тот push,
который его заменил бы.** Именно так `develop` встал 22.07.2026, когда раннер
потерял DNS к `rekor.sigstore.dev` и `cosign sign` перестал отрабатывать.

### Лечение

Удалить неподписанный артефакт в Harbor UI: Project `1cexporter` → Репозитории →
`onec-log-server` → артефакт с красным значком в колонке «Подписанный» → Удалить.
После этого `HEAD` по тегу вернёт 404, и следующий пайплайн пройдёт.

Через API робот этого не может: у `robot$ci-runner` есть `Repository` и
`Artifact Label`, но **нет** ресурса `Artifact`, поэтому `/api/v2.0/projects/…
/artifacts` отвечает 401. Только UI или учётка с правами на артефакты.

Чинить надо **все** заминированные плавающие теги сразу. Если вылечить только
`beta`, `latest` останется битым и первый же пайплайн `main` упрётся в то же 412.

### Почему подпись идёт ДО плавающих тегов

`build-push-app-image` пушит в две фазы: сначала staging-тег `ci-<CI_JOB_ID>`
(в реестре его нет → `HEAD` 404 → content trust не срабатывает), затем
`ci/sign-image.sh` подписывает digest, и только потом уезжают `latest`/`beta`/
`develop`/`<version>`. Инвариант — **плавающий тег никогда не указывает на
неподписанное**. Не переставляйте фазы обратно: любой сбой подписи снова заклинит
репозиторий.

`CI_JOB_ID`, а не `CI_PIPELINE_ID`: на retry job id другой, поэтому staging-тег
новый и `HEAD` по нему снова 404. С pipeline id повторный прогон упёрся бы в
собственный неподписанный staging-тег от неудачной попытки.

### Главный сценарий рецидива — ручной `docker push`

Инвариант замкнут **ровно одной джобой**: `$REGISTRY_IMAGE` используется только в
`build-push-app-image` (остальные `docker push` в `.gitlab-ci.yml` идут в другие
проекты Harbor). Любой ручной push в `onec-log-server` мимо пайплайна оставит
плавающий тег на неподписанном образе и заклинит репозиторий заново.

Если push всё же нужен руками — подписывать сразу же:

```bash
docker push $REG:ci-manual-$(date +%s) | tee /tmp/p.log
D=$(awk '/digest: sha256:/ {d=$3} END {print d}' /tmp/p.log)
COSIGN_PRIVATE_KEY=... COSIGN_PASSWORD=... bash ci/sign-image.sh "$REG" "$D"
docker push $REG:beta        # только после подписи
```

### Отладка упавшей сборки: образ не вытащить

При включённой политике неподписанный артефакт **не скачивается никак** — ни по
тегу, ни по digest. Проверено замером из CI под роботом: оба варианта отвечают
`unknown: The image is not signed by cosign.` Так что `docker pull
…:ci-<job_id>` после упавшей подписи работать не будет; для разбора остаётся лог
джобы, либо временное снятие галочки Cosign.

Артефакты подписи (`sha256-<digest>.sig`) под политику не попадают — Harbor
считает их accessory, поэтому `cosign verify` работает штатно:

```bash
cosign verify --key cosign.pub --insecure-ignore-tlog=true $REG:beta
```

Подробнее про проверку подписи — [DOCKER.md, «Подпись образа»](DOCKER.md).

---

## `/actuator/health` показывает не то, что вы ожидаете

**Симптом A — статус `UNKNOWN` сразу после старта.** Так и задумано: начиная с 2.8.x индикаторы
ClickHouse/Elasticsearch/OpenSearch проверяют бэкенд в фоне, а до первого завершённого обновления
показывать `UP` было бы враньём. Обычно это первые секунды жизни процесса. Важно для
liveness/readiness-проб: убедитесь, что оркестратор не трактует `UNKNOWN` как отказ (или наоборот,
как успех, если вам нужно дождаться реальной проверки).

**Симптом B — статус не меняется, хотя бэкенд уже подняли.** Ответ кэширован. Смотрите деталь
`lastUpdateSeconds`: она показывает возраст снимка. Если он растёт заметно выше
`onec.log.server.health-refresh-interval-sec`, значит очередная проверка зависла и следующие витки
пропускаются — это видно по WARN `... health check exceeded Ns budget`. Ждать восстановления надо
не дольше, чем таймаут самого клиента (для ClickHouse — `connectionTimeout` health-пула, для ES/OS —
request config), после чего цикл возобновится сам.

**Симптом C — `DOWN` с `error=timeout`.** Проверка не уложилась в `health-check-timeout-sec`. Это
про **доступность бэкенда с этого узла**, а не про сам экспортёр: экспорт мог продолжаться, если у
него другой путь до хранилища. Что смотреть: сетевые задержки до хранилища, исчерпание пула на
стороне ClickHouse, `pingMs` в предыдущих ответах.

**Чего health больше не делает.** Он не создаёт баз (раньше конструктор клиента выполнял
`CREATE DATABASE IF NOT EXISTS`) и не участвует в общих пулах экспортёров. Если после апгрейда
пропала база, которую «создавал health», — её надо завести явно или дать экспортёру подняться
первым.

**Симптом D — на свежей инсталляции ClickHouse `DOWN` с `database does not exist`.** Следствие
предыдущего абзаца: при явном `Database=` в строке подключения health ходит именно в эту базу и
честно показывает `DOWN`, пока её никто не создал. Само пройдёт, как только поднимется первый
экспортёр, — или заведите базу заранее. Без явного `Database=` в URL проверка идёт в `system` и от
этого не зависит.

---

## Общие команды диагностики

### Быстрый health-check
```bash
curl -s -u admin:password http://HOST:8080/actuator/health | jq .
```

### Текущие CB состояния
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep '^onec_log_circuit_breaker_state{'
# 0 = CLOSED, 1 = OPEN, 2 = HALF_OPEN
```

### Полный дамп онлайн метрик
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep '^onec_log_' | head -100
```

### JFR continuous recording (для prod)
```bash
jcmd <pid> JFR.start name=baseline settings=profile maxage=6h
# сохранение до файла
jcmd <pid> JFR.dump name=baseline filename=/var/log/1cexporter/baseline.jfr
```

---

## Связанные документы

- [CONFIGURATION.md](CONFIGURATION.md) — параметры `onec.log.*`
- [ARCHITECTURE.md](ARCHITECTURE.md) — producer-consumer + spill flow
- [EXTENSION_POINTS.md](EXTENSION_POINTS.md) — SPI для кастомных storage
- [`dev/prometheus/rules-onec-log.yml`](../dev/prometheus/rules-onec-log.yml) — alert rules
- [`dev/prometheus/recording-onec-log.yml`](../dev/prometheus/recording-onec-log.yml) — recording rules
- [`dev/grafana/provisioning/dashboards/exporter-performance.json`](../dev/grafana/provisioning/dashboards/exporter-performance.json) — основной дашборд
