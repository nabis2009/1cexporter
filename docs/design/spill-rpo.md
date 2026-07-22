# Disk spill + RPO-hold-back — дизайн

Этот документ описывает, как 1cexporter ведёт себя при недоступности основного хранилища:
буферизацию событий на диск (**disk spill**) и удержание курсора (**RPO-hold-back**), а также
явно фиксирует семантику доставки и её граничные случаи (дубли при краше).

На этот документ ссылаются `OnecLogSpillProperties`, `EventLogExporter`, `FallbackEventLogWriter`,
`SpillWatermarkCoordinator` и связанные тесты.

---

## Зачем

Основное хранилище (ClickHouse / Elasticsearch / OpenSearch / Logstash / Loki / Alloy /
VictoriaLogs) может стать временно недоступным (рестарт, сеть, перегрузка). Без буфера экспортёр
либо застопорится, либо потеряет события. Цель — **graceful degradation**: пережить outage без
потери данных и без остановки чтения журнала, гарантируя **at-least-once** доставку.

## Компоненты

- **`FallbackEventLogWriter`** — декоратор над storage-writer'ом. Когда основная запись падает с
  `CircuitBreakerOpenException` / `RetryExhaustedException` / `StorageException`, батч прозрачно
  перенаправляется в `DiskSpillWriter` (вместо проброса ошибки наверх).
- **`DiskSpillWriter`** — WAL-подобный буфер: батчи пишутся в JSON Lines файлы атомарно
  (temp-файл + rename). Ограничен `maxSizeMb`; чистка по TTL и по размеру (eviction).
- **`SpillReplayService`** — по расписанию (`replay-interval-seconds`) перечитывает spill-файлы и
  доливает их в восстановившееся хранилище.
- **`SpillWatermarkCoordinator`** — связывает залитые на spill батчи с gap-free watermark курсора,
  чтобы durable-курсор **не обгонял** данные, лежащие только на локальном (нереплицируемом) диске.

## RPO-hold-back: как удерживается курсор

Курсор экспортёра — это gap-free watermark: позиция, до которой все события **durable** доставлены.
Поведение координатора (`SpillWatermarkCoordinator`), на одну сессию экспорта:

1. **`register(seq, position, itemCount)`** — при сбросе батча в spill его dispatch-sequence
   намеренно **не** подтверждается. Gap-free префикс (а значит и durable-курсор) застывает на этом
   sequence: курсор не уезжает вперёд, пока батч живёт только на spill-диске.
2. **`onReplayed(file)`** — `SpillReplayService` успешно долил файл → sequence подтверждается,
   watermark (и курсор) продвигается.
3. **`reconcileEvicted(aliveFiles)`** — если зарегистрированный, но ещё не реплейнутый файл исчез
   (TTL/size eviction — данные потеряны), потеря учитывается (`recordLoss` → метрика
   `onec_log_events_lost_total`) и watermark **продвигается мимо** него, чтобы один вытесненный
   батч не заморозил курсор навсегда.

Итог: durable-курсор сохраняется только за данными, которые либо уже в хранилище, либо ещё
**гарантированно** на spill-диске. Это и есть RPO-hold-back.

## Семантика доставки: at-least-once (важно)

Доставка — **at-least-once**, не exactly-once. Ключевой граничный случай:

> **Краш с pending spill → дубликаты.** Если процесс падает, имея незаплейенные spill-файлы,
> сохранённый на диск курсор соответствует позиции **до** спилленных батчей (RPO-hold-back держал
> его там специально). На рестарте экспортёр:
> 1. перечитывает журнал с сохранённой (pre-spill) позиции → заново отправляет эти события, **и**
> 2. `SpillReplayService` доливает оставшиеся spill-файлы.
>
> Эти два пути пересекаются → **двойная доставка** перекрытых событий.

Это **сознательный** компромисс: удержание курсора защищает от потери spill-диска (его данные ещё
не durable), ценой возможных дублей при краше. Альтернатива — продвигать курсор сразу при спилле —
дала бы unique-delivery, но потеряла бы данные при утрате spill-каталога. Мы выбираем
**не терять данные**.

Дедупликация — на стороне приёмника, где это поддерживается (например, детерминированные `_id`
для Elasticsearch / OpenSearch — `deterministic-ids`). Остальные backends принимают дубли.

## Поведение по умолчанию и tmpdir-риск

Spill **включён по умолчанию** (`onec.log.spill.enabled=true`). Если `onec.log.spill.directory`
не задан, буфер пишется в системный temp (`java.io.tmpdir/1cexporter-spill`) и логируется WARN.

Это значимое поведение для апгрейда: у всех инсталляций без явной настройки spill окажется
в tmpdir. Последствия:

- **Рестарт/контейнер** может очистить tmpdir → потеря ещё не реплейнутого spill (потеря данных).
- **Долгий outage**: буфер упирается в `maxSizeMb` (по умолчанию 1024 МБ) → eviction оттесняет
  самые старые файлы → `reconcileEvicted` учитывает потерю и продвигает курсор (RPO breach).

**Рекомендация оператору:** в production задавать `onec.log.spill.directory` на персистентный том.

## Конфигурация (`onec.log.spill.*`)

| Свойство                  | Default                          | Назначение                                            |
|---------------------------|----------------------------------|-------------------------------------------------------|
| `enabled`                 | `true`                           | Включить disk spill (для всех удалённых backends)     |
| `directory`               | `java.io.tmpdir/1cexporter-spill`| Каталог spill-файлов; персистентный том в production  |
| `max-size-mb`             | `1024`                           | Лимит суммарного размера; превышение → eviction       |
| `replay-interval-seconds` | `30`                             | Период попыток реплея                                 |
| `ttl-hours`               | `72`                             | TTL spill-файлов (0 = отключить TTL-чистку)           |
| `eviction-enabled`        | `true`                           | Вытеснять старые файлы при превышении `max-size-mb`   |

File storage из spill исключён намеренно: он пишет на тот же локальный диск, что и буфер, и ничего
не выигрывает от него.

## Эксплуатация

Алерты и реакция — в [`docs/RUNBOOKS.md`](../RUNBOOKS.md): `OnecLogSpillStarted`,
`OnecLogSpillBacklogGrowing`, `OnecLogSpillBufferFull`, `OnecLogSpillReplayFailure`.

Ключевые метрики: `onec_log_events_spilled_total`, `onec_log_events_lost_total`,
`onec_log_spill_pending_*`, `onec_log_circuit_breaker_state`.
