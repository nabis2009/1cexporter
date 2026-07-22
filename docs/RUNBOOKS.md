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
curl -s http://HOST:8080/actuator/prometheus | grep -E 'onec_log_events_spilled|circuit_breaker_state'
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
curl -s http://HOST:8080/actuator/prometheus | grep onec_log_spill_pending_bytes
# скорость replay
curl -s http://HOST:8080/actuator/prometheus | grep onec_log_events_spill_replayed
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
curl -s http://HOST:8080/actuator/prometheus | grep -E 'spill_buffer_full|events_spill_dropped'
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
curl -s http://HOST:8080/actuator/prometheus | grep circuit_breaker_state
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
curl -s http://HOST:8080/actuator/prometheus | \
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
curl -s http://HOST:8080/actuator/prometheus | grep 'exporter="_overflow"'
# сколько имён реально активно
curl -s http://HOST:8080/actuator/prometheus | \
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
curl -s http://HOST:8080/actuator/prometheus | \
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
- прерывание записи на shutdown, когда событие уже прочитано, но не записано.

**Почему перезапуск их НЕ перечитает.** Экспортер версионирует курсор по gap-free
watermark: подтверждение батча (успех, spill или потеря) продвигает watermark по
непрерывному префиксу. Это осознанный размен — при терминальном сбое watermark
проходит **над** потерянным батчем, чтобы курсор оставался непрерывным (иначе он
застрял бы навсегда). Следствие: потерянные события не остаются «позади» курсора и
после рестарта не перечитываются.

**Действия:**
1. Коррелировать всплеск `lost` по времени с `OnecLogSpillBufferFull` / circuit breaker
   OPEN / ошибками storage — это первопричина.
2. Включить/расширить spill-буфер (`onec.log.spill.enabled=true`,
   увеличить `onec.log.spill.max-size-mb`), чтобы будущие сбои уходили в `spilled`,
   а не в `lost`.
3. Post-mortem: объём потерь = значение счётчика; восстановление из исходных `.lgp`
   возможно только ручным реэкспортом с более ранней позиции.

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
curl -s http://HOST:8080/actuator/prometheus | grep -E 'onec_log_events_read_total|onec_log_cursor_failures_total'
# spill не копит бесконечно (RPO-курсор не застрял):
curl -s http://HOST:8080/actuator/prometheus | grep -E 'onec_log_spill_pending_files'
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

## Общие команды диагностики

### Быстрый health-check
```bash
curl -s http://HOST:8080/actuator/health | jq .
```

### Текущие CB состояния
```bash
curl -s http://HOST:8080/actuator/prometheus | \
  grep '^onec_log_circuit_breaker_state{'
# 0 = CLOSED, 1 = OPEN, 2 = HALF_OPEN
```

### Полный дамп онлайн метрик
```bash
curl -s http://HOST:8080/actuator/prometheus | grep '^onec_log_' | head -100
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
