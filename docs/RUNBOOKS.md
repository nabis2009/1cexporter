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
С 2.9 (#122) у Loki, Alloy, VictoriaLogs, ES/OS и Logstash батч уходит в буфер через секунды после начала
сбоя: запись повторяет неудачную попытку записи — отправку или подключение — `maximum-retries` раз с паузами
(с умолчаниями 3,5–7 с), а не ждёт минутами цикл подключения (ADR-0010). Поэтому спилл видят и сбои,
которые раньше запись пересиживала сама. ClickHouse запись не повторяет, и #122 его не менял: батч уходит в
буфер на первой неудаче записи — сразу или после ожидания соединения из пула, до
`pool-connection-timeout-ms` (30 с).
**Симптомы в Grafana:** Spill Events (rate) — ненулевой рост `onec_log_events_spilled_total`.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E 'onec_log_events_spilled|circuit_breaker_state'
```
`onec_log_circuit_breaker_state` — состояние circuit breaker хранилища, с 2.9 по серии на экспортёр (метки
`destination`, `exporter`, `qualifier`, #115). `1` (OPEN) — backend не обслуживает запросы этого экспортёра.
`2` (HALF_OPEN) — CB после ожидания пробует backend. У Loki, Alloy и VictoriaLogs HALF_OPEN может штатно держаться
часами на простаивающей ИБ, если backend отвечает 4xx на батч из буфера: такой ответ пробой не считается
(ADR-0009), а сам батч — забота [OnecLogSpillQuarantined](#oneclogspillquarantined). `NaN` — у экспортёра сейчас
нет сессии: прежняя отказала, и цикл выжидает паузу перед повторной попыткой
([где смотреть причину](#где-смотреть-причину)). Путь, ждущий слота, `NaN` не даёт: слот ждёт уже живая сессия, и
гейдж показывает её circuit breaker. Отвергает ли circuit breaker запись прямо сейчас, показывает
[OnecLogCircuitBreakerRejecting](#oneclogcircuitbreakerrejecting).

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

Серия принадлежит буферу одного экспортёра (`exporter`+`qualifier`) и снимается при его остановке
или самозавершении; до 2.9 она висела до перезапуска процесса с замороженным значением, и алерт
мог держаться на давно остановленном экспортёре.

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
# du законно больше pending_bytes: разницу занимают осиротевшие .tmp
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep onec_log_spill_temp_bytes
```

> `du` по каталогу не равен `onec_log_spill_pending_bytes`. Бюджет `max-size-mb` считает только
> восстановимые данные, а `spill-*.jsonl.tmp`, оставшиеся после смерти процесса, занимают место
> сверх него ([ADR-0005](adr/0005-spill-budget-counts-recoverable-data-not-disk-usage.md)). Их
> объём показывает `onec_log_spill_temp_bytes`; подметаются они сами, не раньше чем через 24 часа
> после создания — писателем своего каталога и общим подборщиком `SpillTempFileSweeper` (при старте
> и раз в час, в том числе в каталогах удалённых экспортёров — [ADR-0020](adr/0020-abandoned-spill-directories-sweep-temp-only.md)).
> Непроигранные `spill-*.jsonl` и `quarantine/` в брошенных каталогах автоматически не удаляются —
> см. [Брошенные каталоги спилла](#брошенные-каталоги-спилла-без-живого-экспортёра). Метрика считает **все** `.tmp`, включая
> записи в полёте (по имени они неразличимы), но те живут секунды и весят один батч — поэтому
> смотреть надо на **устойчиво** высокое значение, а не на одиночный замер. Устойчиво высокое
> означает, что процесс регулярно умирает в середине записи: разбираться надо с остановками, а не
> с `max-size-mb`.

**Действия:**
1. Срочно: увеличить `onec.log.spill.max-size-mb` в runtime-конфиге и перезапустить rolling.
2. Срочно: ускорить replay (`onec.log.spill.replay-interval-seconds` → 5-10).
3. Если backend умер надолго — переключить на резервный через `storages.json`.
4. Post-mortem: оценить запас по disk capacity, возможно пересмотреть `max-size-mb` на постоянно.

**Rollback:** не требуется (функциональность spill предшествует этому MR).

### Брошенные каталоги спилла (без живого экспортёра)

При удалении экспортёра из `exporters.json`, смене пути журнала или `storageId`, либо уходе ИБ из
кластера его каталог `<база>/<бэкенд>/<ИБ>-<квалификатор>` остаётся без писателя. Просроченные
`.jsonl.tmp` (> 24 ч) в нём подметает `SpillTempFileSweeper`, но непроигранные `spill-*.jsonl`,
`quarantine/` и сам каталог автоматически **не удаляются**, чтобы не потерять события остановленного
или перезапускающегося экспортёра ([ADR-0020](adr/0020-abandoned-spill-directories-sweep-temp-only.md)).

**Проверка:**
```bash
# 1. Сравнить общий объём в health (обходит всё дерево) с суммой живых писателей в Prometheus
curl -s -u admin:password http://HOST:8080/actuator/health | jq '.components.spillBuffer.details | {bufferCount, pendingFiles, sizeBytes, quarantineFiles, quarantineBytes, tempFileBytes}'
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep onec_log_spill_pending_bytes
# 2. Посмотреть каталоги на диске и их содержимое
du -sh /path/to/spill/*/*
ls -la /path/to/spill/<backend>/<db>-<qualifier>/
```

**Действия:**
1. Убедиться, что экспортёр для этого `<db>-<qualifier>` действительно выведен из эксплуатации, а не
   остановлен вручную, не ждёт паузу ревайвала и не обслуживается другим экземпляром на общем томе.
2. Если в каталоге есть нужные `spill-*.jsonl` или `quarantine/`, заархивировать их либо перенести
   в буфер живого экспортёра того же бэкенда перед удалением.
3. Удалить подтверждённо брошенный каталог целиком: `rm -rf /path/to/spill/<backend>/<db>-<qualifier>`.

---

## OnecLogSpillSizeUnconfirmed

**Severity:** warning
**Что случилось:** Писателю не удалось перечислить свой каталог спилла при создании, и он не знает,
сколько восстановимых данных лежало там до него. Бюджет `max-size-mb` каппирует только то, что
писатель записал сам; буфер продолжает работать, но может перерасти лимит на объём того,
что уже лежало в каталоге. События при этом **не** теряются — это осознанный выбор ([ADR-0006](adr/0006-unconfirmed-spill-size-underapplies-the-budget-not-blocks-writes.md)).
**Симптомы в Grafana:** Spill Pending Bytes ниже, чем показывает `du` по каталогу. В каноническом
случае (каталог `0300`) компонент `spillBuffer` в `/actuator/health` переходит в **`UNKNOWN`**
(с ненулевыми `unreadableDirectories` и `scanFailures`, а при недоступности всего корня спилла —
с `stale: true` после трёх интервалов обновления), при этом остальные читаемые буферы продолжают
обновляться, а общий статус `/actuator/health` остаётся `UP` (Docker `HEALTHCHECK` контейнер не
перезапускает). `DOWN` при низком `pending_bytes` бывает тогда, когда обход health проходит, а обход
писателя нет (или когда другой читаемый буфер превысил 90%).

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep -E "onec_log_spill_(size_unconfirmed|health_scan_failures)"
# статус компонента UNKNOWN + unreadableDirectories / stale / scanFailures показывают неполный или устаревший обход
curl -s -u admin:password http://HOST:8080/actuator/health | jq '.components.spillBuffer'
du -sh /path/to/spill/*/*/*
# причина отказа листинга — в WARN писателя
journalctl -u 1cexporter -n 500 | grep "Cannot establish the spill size baseline"
```

> **Как читается health в этом состоянии (обновлено в #94).** Обход `SpillBufferHealthIndicator`
> идёт тем же uid по тому же каталогу, но отказы изолированы по-каталожно: один нечитаемый буфер
> (`0300`) не замораживает статистику остальных. При ненулевом `unreadableDirectories` либо
> устаревшем снимке (`stale: true`, старше 3 интервалов обновления = 90 с) компонент `spillBuffer`
> отдаёт статус **`UNKNOWN`** (а не `UP`) и инкрементирует счётчик
> `onec_log_spill_health_scan_failures_total`; общий `/actuator/health` при этом остаётся `UP`,
> чтобы Docker `HEALTHCHECK` не перезапускал контейнер впустую.
>
> Если же обход health проходит, а писателя нет, картина обратная: DOWN при низком
> `onec_log_spill_pending_bytes` — **не** противоречие, а признак ровно этого состояния, гейдж берёт
> число у писателя, который своего каталога не видел. Это вторая законная причина расхождения `du`
> с `pending_bytes`; первая — осиротевшие `.tmp` (ADR-0005), их показывает
> `onec_log_spill_temp_bytes`.

**Действия:**
1. Проверить права на каталог спилла: листинг требует `r` на каталоге, а запись — `wx`. Каталог
   `0300` даёт писать, но не перечислять — ровно этот случай.
2. Проверить том: `dmesg | grep -i "i/o error"`, состояние NFS-маунта, лимит открытых файлов
   (`EMFILE` бьёт по обходу каталога).
3. Если ФС здорова, состояние закрывается само — при первой записи либо на ближайшем
   `replay-interval-seconds`; в логах появится INFO `Spill size baseline established` с `tracked` и
   `actual`, то есть с величиной недосчёта.
4. Пока состояние держится, следить за `du` по каталогу, а не за `pending_bytes` и не за статусом
   health: на томе, нарезанном впритык под `N × max-size-mb`, перерасход упирается в место.
5. Если `onec.log.spill.replay-interval-seconds` выставлен в 1800 или больше, этот алерт ненадёжен:
   при простаивающем писателе тики приходят не чаще окна `increase[30m]`, и алерт даёт короткие
   вспышки, а может не сработать ни разу, хотя состояние держится. Молчание алерта в этом режиме не означает,
   что состояние ушло, — проверяйте счётчик напрямую. Поднимите окно в `rules-onec-log.yml` вместе с
   интервалом.

**Rollback:** не требуется.

---

## OnecLogSpillReplayFailure

**Severity:** warning
**Что случилось:** батч в буфере спилла экспортёра `{{ $labels.exporter }}` держит курсор дольше
30 минут (`onec_log_spill_oldest_held_age_seconds > 1800`). Курсор стоит на этом батче: всё, что
экспортёр записал после него, при рестарте будет перечитано и записано повторно.
**Симптомы в Grafana:** панели для возраста нет; gauge `onec_log_spill_oldest_held_age_seconds` растёт линейно, на панели «Spill Pending Files / Bytes» файлы этого буфера не уходят в ноль.

С #112 алерт смотрит на возраст, а не на `rate(onec_log_events_spill_replayed_total) == 0`. Прежняя
форма молчала, пока проигрывались буферы других экспортёров того же бэкенда, и не срабатывала вовсе
после рестарта, если ни один файл ещё не проигран.

Одиночный безнадёжный батч сюда обычно не доходит: при настройках по умолчанию карантин снимает его
за пару минут, если хранилище тем временем принимает свежие события (сколько проходов и почему —
ADR-0008; см. также [OnecLogSpillQuarantined](#oneclogspillquarantined)). Известные причины, когда
алерт всё-таки горит:

- **хранилище не принимает ничего** — сбой длиннее 30 минут; replay ждёт, неудачи не засчитываются;
- **ИБ простаивает** — свежих событий нет, и засчитать неудачу безнадёжного батча нечем: курсор
  держится до первых событий, но и перечитывать за ним нечего;
- **карантин выключен** (`onec.log.spill.quarantine-after-failures: 0`) — безнадёжный батч держит
  курсор до `ttl-hours`, как до #112;
- **десятки безнадёжных файлов разом** — карантин снимает их по одному за проход: пять — около
  8 минут, двадцать — около получаса;
- **поток безнадёжных батчей** — хранилище отвергает новые батчи чаще, чем раз в «порог» проходов
  (полторы минуты по умолчанию), и карантин за притоком не успевает (#120). В логе WARN
  `Failed to replay spill file` идут по новым файлам один за другим, `onec_log_spill_quarantine_files`
  растёт медленнее `onec_log_spill_pending_files`. Причину искать, как для
  [OnecLogSpillQuarantined](#oneclogspillquarantined): что именно хранилище отвергает в новых данных;
- **replay не может прочитать каталог буфера** — права, сбойный диск, протухший дескриптор NFS/SMB.
  На каждом проходе WARN `Failed to list spill files` — и когда каталог ломается посреди листинга. До
  #137 такой сбой в уборке останавливал replay до перезапуска процесса без единой строки в журнале;
- **`Error` в replay файла** — ERROR `Spill file … could not be replayed: <Error>` со стектрейсом,
  повторы той же причины — WARN одной строкой. `Error` о батче ничего не говорит: файл не
  засчитывается, в карантин не уходит, а уходит в конец очереди и держит курсор, пока причину не
  устранят (ADR-0014). Тот же `Error` обычно ломает и свежие записи, и тогда экспортёр ещё и в
  отказе — [«Отказ с причиной `Error`»](#отказ-с-причиной-error).

**Проверка:**
```bash
# что с хранилищем этого экспортёра: state 1 (OPEN) — его вызовы падали подряд, хранилище, скорее всего,
# недоступно; NaN — сессии сейчас нет. OPEN бывает и застарелым: из OPEN circuit breaker выходит только на
# вызове (ADR-0009), и без вызовов гейдж держит 1 и после того, как хранилище ожило (OnecLogCircuitBreakerRejecting)
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_(circuit_breaker_state|spill_replay_failures_total|spill_oldest_held_age_seconds)\{.*exporter="<ИБ>"'
# логи этого экспортёра. Replay: первая неудача файла — WARN, повторы — DEBUG; Error в replay файла и сбой
# шага прохода — ERROR со стектрейсом в первый раз, повторы той же причины — WARN. ES/OS: документ,
# который хранилище не приняло, — WARN в первый раз, повторы — DEBUG, пока хранилище помнит документ
# (в памяти сессии до 10 000 пар «документ — причина», давно не встречавшиеся забываются, забытый
# пишется снова). Loki, Alloy, VictoriaLogs, ClickHouse и Logstash пишут строку о непринятой записи
# на каждом вызове
journalctl -u 1cexporter -n 500 | grep -E "Failed to replay spill file|Quarantined spill file|Failed to list spill files|could not be replayed|Spill replay pass for|Index error doc"
```

**Действия:**
1. CB OPEN или все записи падают — чинить хранилище по его runbook; буфер проиграется сам.
2. Карантин выключен, хранилище принимает свежие события, а `onec_log_spill_replay_failures_total`
   растёт — это безнадёжный батч. Файл назван в WARN `Failed to replay spill file` — в логе он один
   раз за сессию, повторы на DEBUG; у ES/OS причина — в WARN `Index error doc`. Либо включить
   карантин, либо разобрать файл руками, как в [OnecLogSpillQuarantined](#oneclogspillquarantined).
3. `Failed to list spill files` — права: владелец процесса `onec` (uid 1001 в Docker) должен иметь rw
   на каталог спилла. Если права в порядке, а в причине `Input/output error` или `Stale file handle`,
   — диск или сетевая ФС под каталогом: чинить её, буфер проиграется сам.
4. ERROR `Spill file … could not be replayed` с `Error` в причине — сломан код или его окружение, а
   не батч: действовать по [«Отказ с причиной `Error`»](#отказ-с-причиной-error). Файл в карантин не
   уйдёт, после починки проиграется сам.
5. ERROR `Spill replay pass for …: the … step failed` — упал шаг прохода: уборка (`cleanup`) или сверка
   вытеснений (`eviction reconcile`). Остальные шаги работают, следующий проход пробует снова
   (ADR-0014). Пока падает уборка, TTL и вытеснение не работают, и буфер растёт до `max-size-mb`.
   Стектрейс первой строки — в issue.

**Rollback:** не требуется.

---

## OnecLogSpillQuarantined

**Severity:** warning
**Что случилось:** в карантине буфера спилла экспортёра `{{ $labels.exporter }}` лежат батчи
(`onec_log_spill_quarantine_files > 0`). Хранилище раз за разом отвергало эти батчи, принимая при
этом другие события, и replay отложил их (ADR-0008). Курсор отпущен — экспорт идёт дальше. Данные
не потеряны: файл лежит на диске до `onec.log.spill.ttl-hours` (72 ч по умолчанию), потом удаляется.
Файл с меткой `-released` при этом учитывается в `onec_log_events_lost_total` — его переезд отпустил
курсор, и других копий нет; файл без метки — дубль перечитанных событий, не учитывается.

**Симптомы в Grafana:** панели нет; gauge `onec_log_spill_quarantine_files` / `onec_log_spill_quarantine_bytes`, счётчик `onec_log_events_spill_quarantined_total`. На панели «Spill Pending Files / Bytes» при переезде файлы буфера падают — карантин в буфер не входит.

Признание вероятное, а не доказанное. Неудача засчитывается файлу, только если с прошлой неудачи
хранилище приняло что-то другое (`Error`, который сообщила запись replay, не засчитывается никогда —
ADR-0014), поэтому сбой хранилища или истёкший доступ карантин не вызывают.
Ложное срабатывание возможно, когда свежие события и старый батч идут в разные места — например,
в ES/OS старый батч пишется в индекс прошлого месяца, закрытый или переведённый в read-only.

**Где лежит:** `<spill.directory>/<бэкенд>/<ИБ>-<квалификатор>/quarantine/` — JSON Lines, по событию
на строку. Имя то же, что было в буфере; если переезд отпустил курсор — с меткой:
`spill-<метка>-<seq>-released.jsonl`.

**Проверка:**
```bash
# причина — в WARN при переезде: текст последней ошибки хранилища. У ES/OS он говорит только,
# сколько документов не принято; за что — в WARN `Index error doc`. Его пишут, когда хранилище
# впервые не принимает документ; повторы — на DEBUG, пока хранилище помнит документ (до 10 000 пар
# «документ — причина», давно не встречавшиеся забываются)
journalctl -u 1cexporter | grep -E "Quarantined spill file|Index error doc"
# что лежит в карантине
find "$SPILL_DIR" -path '*/quarantine/*.jsonl' -exec ls -l {} +
curl -s -u admin:password http://HOST:8080/actuator/health | jq '.components.spillBuffer.details | {quarantineFiles, quarantineBytes}'
```

**Действия:**
1. По тексту ошибки понять, что хранилище не принимает: слишком длинная строка (Loki
   `line too long`), несовпадение типа поля в маппинге ES/OS, закрытый индекс и т.п.
2. Если причина устранима (поднят лимит, открыт индекс, поправлен маппинг) — вернуть файл в буфер:
   ```bash
   mv "$DIR/quarantine/spill-<метка>-<seq>-released.jsonl" "$DIR/"
   ```
   Имя не менять: метка нужна, если файл снова уйдёт в карантин или буфер удалит его по TTL или
   вытеснит по `max-size-mb` — тогда это тоже учтётся в `onec_log_events_lost_total`. Replay подхватит
   его на ближайшем проходе. Удачный replay удалит файл, новая засчитанная неудача вернёт его в
   карантин. Курсор при этом уже не держится: батч отпущен при первом переезде.
3. Если батч действительно не нужен — удалить файл. В `events.lost` он тогда не попадёт: учёт идёт
   только по удалению самим экспортёром — по TTL или вытеснению.

**Дубли в карантине.** После новой сессии экспортёра — рестарта процесса, повторной попытки после
отказа, остановки и запуска — в карантине может оказаться два файла с одними событиями: файл прошлой
сессии (без метки) и новая копия (`-released`) — курсор не уходил за батч, и события перечитаны из
журнала. Счётчик `onec_log_events_spill_quarantined_total` и учёт потери при удалении
считают только файлы с меткой, а gauge файлов — всё, что на диске. Возвращать в буфер достаточно
файл с меткой; двойник без метки можно удалить.

**Rollback:** `onec.log.spill.quarantine-after-failures: 0` выключает карантин — безнадёжный батч
снова держит курсор до `ttl-hours`.

---

## OnecLogEventsLost

**Severity:** critical
**Что случилось:** экспортёр `{{ $labels.exporter }}` безвозвратно потерял события: их не приняли ни
хранилище, ни буфер спилла, и курсор ушёл за них — из журнала они больше не читаются
(`onec_log_events_lost_total` вырос). С 2.9 счётчик растёт только на настоящей потере: то, что следующая
сессия перечитает, идёт в `onec_log_events_discarded_total` (ADR-0012). Откуда потеря — сбой хранилища
при выключенном или переполненном спилле, `Error` на записи у хранилища без сохраняемого курсора,
вытеснение непроигранного файла спилла,
удаление файла `-released` по TTL — раздел [Метрика lost](#метрика-lost-безвозвратная-потеря-не-дубликаты).
**Симптомы в Grafana:** Events Lost (rate) — ненулевой ряд экспортёра.

Когда горит, по замеру promtool (`dev/prometheus/tests/loss_test.yml`, сетка 15 с): с того скрейпа, на
котором счётчик вырос, — `for` нет; гаснет, когда из окна 15 минут уходит последний скрейп перед потерей, —
примерно через 15 минут после последней потери (на сетке 15 с — через 14 мин 45 с). Потери чаще раза в
15 минут держат его без перерыва, реже — дают отдельные вспышки.

Потеря может прийти через часы после сбоя. Если курсор держал батч в буфере спилла, потеря за ним
засчитывается, когда replay или вытеснение пропустят курсор, — сбой тогда давно кончился, а во время него
горел [OnecLogSpillBufferFull](#oneclogspillbufferfull).

Алерт не видит:
- одиночную потерю до первого скрейпа экспортёра, которого Prometheus ещё не видел: ряд приходит сразу
  ненулевым, и `increase()` роста не находит. Ветки на такой случай нет намеренно: после простоя
  Prometheus дольше 15 минут она подняла бы critical у каждого экспортёра, у которого когда-либо была
  потеря. Сверка — сырой счётчик (ниже);
- потерю, после которой экспортёр остановили или процесс упал раньше следующего скрейпа: ряд уходит
  вместе с экспортёром;
- потерю мимо этого счётчика: отклонённые записи — [OnecLogEventsRejected](#oneclogeventsrejected),
  принудительная ротация читателем — [OnecLogReaderRotationForced](#oneclogreaderrotationforced),
  сброс узла парсером — [OnecLogParserDataDropped](#oneclogparserdatadropped), ошибка конвертации —
  [OnecLogConverterFailures](#oneclogconverterfailures), пропуск ядовитой записи конвертером —
  [OnecLogConverterPoisonSkipped](#oneclogconverterpoisonskipped).

Метки — `destination` и `exporter`, `qualifier` нет: ИБ, которая пишет в два хранилища одного типа, даёт
один ряд, и какое из них теряет, видно по журналу. `exporter="_overflow"` — экспортёры сверх
`onec.log.metrics.max-tracked-exporters`.

Правило рассчитано на семантику 2.9. На 2.8 `lost` рос и на рестарте посреди сбоя хранилища, и с
приложением 2.8 правило горело бы critical на каждом таком рестарте: обновляйте правила вместе с
приложением.

**Проверка:**
```bash
# сколько потеряно — по хранилищам и экспортёрам
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep '^onec_log_events_lost_total'
# что было со спиллом и circuit breaker
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_(spill_buffer_full_total|events_spill_dropped_total|circuit_breaker_state)'
# батчи, которые не взяли хранилище и буфер; потерю из них решает курсор позже
journalctl -u 1cexporter | grep -E "items not delivered|items not spilled|Failed to spill"
```

**Действия:** раздел [Метрика lost](#метрика-lost-безвозвратная-потеря-не-дубликаты), «Действия»:
найти первопричину по времени, включить или расширить спилл, потерянное вернуть ручным реэкспортом с более
ранней позиции.

**Rollback:** не требуется.

---

## OnecLogEventsRejected

**Severity:** critical
**Что случилось:** OTLP-коллектор (Alloy) принял запрос, но явно отклонил часть записей
(`partial_success.rejected_log_records`), и `onec_log_events_rejected_total` вырос. Батч считается
доставленным, курсор ушёл за него, а какие записи отклонены, протокол не сообщает — повторить их нечем,
события потеряны безвозвратно. В `onec_log_events_lost_total` они не попадают, и
[OnecLogEventsLost](#oneclogeventslost) о них молчит. Не путать с
[OnecLogCircuitBreakerRejecting](#oneclogcircuitbreakerrejecting): там хранилище вызова не видело.
**Симптомы в Grafana:** Events Rejected (rate) — ненулевой ряд `destination`.

Когда горит — как `OnecLogEventsLost` (`dev/prometheus/tests/loss_test.yml`): с первого скрейпа роста и
примерно 15 минут после последней отклонённой записи. Коллектор отклоняет записи по их данным, и такие
записи идут в каждом батче, поэтому обычно алерт горит, пока причину не устранят.

Метка одна — `destination`: счётчик ведёт хранилище, а оно экспортёра не знает. Конкретную ИБ и
экспортёр называет MDC строки ERROR `Alloy rejected` (`exporterId`, `databaseName`, `storageType` — с 2.9,
#135). Какие экспортёры пишут в Alloy, дополнительно видно по
`onec_log_events_exported_total{destination="alloy"}`.

**Проверка:**
```bash
# сколько записей отклонено
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep '^onec_log_events_rejected_total'
# за что: сообщение коллектора; N — сырое число из ответа, в счётчик идёт не больше размера батча M
journalctl -u 1cexporter | grep "Alloy rejected"
# кто пишет в Alloy
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep '^onec_log_events_exported_total{destination="alloy"'
```

**Действия:**
1. По сообщению коллектора понять, что не так с записями: кривая отметка времени, атрибут больше лимита
   коллектора и т.п.
2. Поднять лимит коллектора или поправить источник данных. Уже отклонённые записи вернёт только ручной
   реэкспорт с более ранней позиции после исправления, и принятые записи того же диапазона приедут
   повторно.

**Rollback:** не требуется.

---

## OnecLogConverterFailures

**Severity:** critical
**Что случилось:** конвертер не смог превратить событие файла `{{ $labels.file }}` в запись и пропустил
его, `onec_log_converter_failures_total` вырос. Курсор уходит за него, и до хранилища событие не
дойдёт. Причины — битая или пустая дата события, узел короче 17 полей (с 2.9; раньше такой узел
пропускался без счётчика и без строки в журнале), ошибка разбора полей, неожиданное исключение
конвертера. В `onec_log_events_lost_total` эти события не попадают: экспортёр их не видел. `Error` сюда не
входит (с 2.9, #140): на нём экспортёр отказывает, а событие перечитывается — раздел [«Отказ с причиной
`Error`»](#отказ-с-причиной-error). Сбой разрешения ссылок — не прочитался `1Cv8.lgf`, его нет, поставщик
ссылок бросил исключение — тоже (с 2.9, #147): раздел [«Сбой чтения `1Cv8.lgf`»](#сбой-чтения-1cv8lgf).
**Симптомы в Grafana:** Conversion Failures (rate) — ненулевой ряд `failures <файл>`.

Когда горит — как `OnecLogEventsLost`, по замеру promtool (`dev/prometheus/tests/converter_test.yml`,
сетка 15 с): с того скрейпа, на котором счётчик вырос, — `for` нет; гаснет примерно через 15 минут после
последней ошибки (на сетке 15 с — через 14 мин 45 с). Ошибки чаще раза в 15 минут держат его без
перерыва.

Метка `file` — имя файла без пути, а имена `.lgp` у разных ИБ совпадают: ряд у одноимённых файлов общий,
и какая ИБ потеряла событие, алерт не скажет. Это говорит журнал: строка конвертера пишется в потоке
сессии, и в её префиксе `[exporterId/databaseName/storageType/lgpFile/phase]` есть ИБ. Счёт идёт по
попыткам: событие, перечитанное до того, как курсор сохранили за ним (сессия упала раньше), считается
снова.

Алерт не видит:
- ошибку на первой же конвертации файла в процессе: ряд файла заводится на первом вызове и тогда
  приходит сразу ненулевым, а `increase()` роста не находит. Обычно первым идёт сконвертированное
  событие, и ряд к ошибке уже снят нулём. Ветки на такой случай нет намеренно — та же причина, что у
  `OnecLogEventsLost`, и рядов здесь до тысячи файлов. Сверка — сырой счётчик и журнал (ниже);
- ошибку на первом вызове после вытеснения метров файла из кеша: метры хранятся для тысячи имён файлов,
  при вытеснении ряд снимается и потом заводится заново, и ошибка, пришедшая первой, может пройти мимо
  так же. Бывает, когда через конвертер прошло больше тысячи разных имён — например, при догоне архива;
- ошибку, после которой процесс упал раньше следующего скрейпа.

**Проверка:**
```bash
# по каким файлам и сколько попыток
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep '^onec_log_converter_failures_total'
# какая ИБ, позиция и причина
journalctl -u 1cexporter | grep -E "Failed to convert event|Skipping malformed event|Unexpected error converting event"
```

**Действия** — по строке журнала:
1. WARN `Failed to convert event … invalid event date '…'` или `missing event date`, WARN `Skipping
   malformed event … N fields, at least 17 expected` — запись в `.lgp` испорчена: обычно аварийная
   остановка сервера 1С посреди записи или сбой диска. Вернуть событие нельзя — его нет в источнике.
   Посмотреть файл по позиции из строки; если таких строк много подряд, проверить диск и целостность
   журнала.
2. WARN `Failed to convert event … : <сообщение>` — ошибка разбора полей события. До 2.9 за ним мог
   стоять сбой разрешения ссылок — сообщение `Failed to resolve references` или `I/O error while reading
   LGF file`, в том числе `Error`, — а за ERROR `Unexpected error converting event` в п. 3 — отсутствующий
   `1Cv8.lgf` или закрытый `LgfReader`. Теперь на них экспортёр отказывает, и сюда они не попадают (#140,
   #147).
3. ERROR `Unexpected error converting event` со стектрейсом — дефект конвертера, а не данных. Завести
   issue со стектрейсом, файлом и позицией; после исправления событие вернёт ручной реэкспорт с более
   ранней позиции.

**Rollback:** не требуется.

---

## OnecLogConverterPoisonSkipped

**Severity:** critical
**Что случилось:** на событии файла `{{ $labels.file }}` разрешение ссылок — пользователя, компьютера,
метаданных и прочего из `.lgf` — раз за разом не укладывалось в
`onec.log.converter.reference-resolution-timeout-sec` (5 с). Каждый такой таймаут перезапускает сессию
с курсора, и после трёх таймаутов подряд на той же позиции (`MAX_POISON_RESTARTS`) запись признаётся
ядовитой: следующая сессия пропускает её, чтобы экспорт не стоял вечно, и
`onec_log_converter_poison_skipped_total` растёт. Курсор ушёл дальше, событие потеряно. В отличие от
битой записи, само событие в журнале цело: его можно вернуть, когда причина таймаута снята.
**Симптомы в Grafana:** Conversion Failures (rate) — ряд `poison_skipped <файл>`; до него — Reference
Timeouts (rate) по тому же файлу.

Когда горит — как [OnecLogConverterFailures](#oneclogconverterfailures): с первого скрейпа роста и
примерно 15 минут после последнего пропуска. Слепого пятна первого сэмпла здесь практически нет:
пропуску предшествуют таймауты на том же файле, и ряд к нему уже снят нулём. Метка `file` и поиск ИБ по
журналу — как там.

Ядовитые позиции менеджер помнит в памяти, по экспортёру: остановка экспортёра и рестарт процесса их
забывают. Счёт идёт по попыткам, как у ошибок: если сессия упала раньше, чем курсор сохранили за
пропущенным событием, следующая перечитает его, снова пропустит и снова посчитает. Если позицию к тому
времени уже забыли, событие снова проходит таймауты и пропускается только после трёх подряд — или
конвертируется, если причина таймаута снята.

**Проверка:**
```bash
# пропуски и таймауты, которые к ним привели
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_converter_(poison_skipped|reference_timeout)_total'
# какая ИБ и позиция
journalctl -u 1cexporter | grep "Skipping poison event"
```

**Действия:**
1. Найти, почему разрешение ссылок медленное: большой `.lgf`, медленный или сетевой диск под каталогом
   журнала, перегруженный хост. Таймауты на многих файлах сразу — признак общей причины, а не одной
   записи.
2. Если причина в объёме `.lgf` или скорости диска, поднять
   `onec.log.converter.reference-resolution-timeout-sec`.
3. Пропущенное событие вернёт ручной реэкспорт с позиции до пропуска; принятые события того же
   диапазона приедут повторно.

**Rollback:** не требуется.

---

## OnecLogReaderRotationForced

**Severity:** critical
**Что случилось:** при появлении нового `.lgp` читатель пытался дочитать старый файл
`{{ $labels.file }}` до чистого конца потока, но запись в старый файл продолжалась дольше
`onec.log.rotation-drain-timeout-ms` (по умолчанию 2000 мс). Читатель переключился на новый файл
принудительно, увеличив `onec_log_reader_rotation_forced_total{file}`. События, дописанные в
старый файл после переключения, потеряны безвозвратно. Счётчик считает переключения, а не события
(объём потерь неизвестен), и в `onec_log_events_lost_total` эти события не попадают.
**Симптомы в Grafana:** в логе WARN `Old .lgp '…' is still being written …; switching anyway`;
счётчик `onec_log_reader_rotation_forced_total{file}` отличен от нуля.

Когда горит (проверено `promtool` в `dev/prometheus/tests/rotation_test.yml`, сетка 1 мин):
- счётчик по файлу регистрируется лениво при первом принудительном переключении и у конкретного
  файла обычно инкрементируется ровно один раз — при уходе с него. Поэтому правило имеет вторую
  ветку «ненулевой ряд моложе 15 минут» (по образцу [OnecLogParserDataDropped](#oneclogparserdatadropped)):
  алерт загорается с первого скрейпа ряда и гаснет через 15 минут;
- если принудительная ротация случится на одноимённом файле другой ИБ, срабатывает первая ветка
  `increase(...[15m]) > 0`, и алерт снова горит 15 минут;
- короткий пропуск скрейпа или перезапуск Prometheus (< 1 часа) ложного срабатывания не даёт
  (`present_over_time(...[1h] offset 15m)`); при простое Prometheus на час и больше старый
  ненулевой ряд временно выглядит молодым — сверка по строке WARN в логе ниже.

Метка `file` — имя файла без пути, ряд общий у одноимённых файлов разных ИБ; конкретную ИБ и число
успевших дочитаться событий (`drained`) называет MDC строки WARN в журнале. Счётчики живут в
Caffeine-кэше (до 1000 файлов).

**Проверка:**
```bash
# какие файлы переключались принудительно
curl -s -u admin:password http://HOST:8080/actuator/prometheus | grep '^onec_log_reader_rotation_forced_total'
# какая ИБ, время ожидания и сколько событий успело дочитаться
journalctl -u 1cexporter | grep "is still being written"
```

**Действия:** подробный разбор — раздел
[Ротация `.lgp`: пропуск файла или потеря хвоста](#ротация-lgp-пропуск-файла-или-потеря-хвоста):
1. Проверить, не держит ли старый `.lgp` посторонний процесс (копирование, антивирус, резервное
   копирование) и нет ли перегрузки диска.
2. Если WARN повторяется на каждой ротации на нагруженном диске — поднять
   `onec.log.rotation-drain-timeout-ms` (`ONEC_LOG_ROTATION_DRAIN_TIMEOUT_MS`).
3. Потерянный хвост старого `.lgp` при необходимости можно выгрузить отдельным прогоном CLI
   (`onec-log-cli export`) или в архивном режиме на копии файла (возможны дубли уже дочитанных
   событий этого файла).

**Rollback:** не требуется.

---

## OnecLogSpillReplaySlow

**Severity:** warning
**Что случилось:** p95 latency проигрывания одного spill-файла > 5 сек.
**Симптомы в Grafana:** Spill Replay Latency (p50/p95/p99) — p95 линия выше 5s.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep 'onec_log_spill_replay_duration_seconds{'
```
Таймер публикуется как summary: серии `{quantile="0.5|0.95|0.99"}`, `_count`, `_sum`. Серий
`_bucket` у приложения **нет** (гистограмма не включена), поэтому `histogram_quantile(...)` по
этой метрике всегда пуст — алерт читает `{quantile="0.95"}` напрямую.
Если p99 >> p95 — это одиночные "крупные" файлы; если p50 тоже растёт — деградация backend.

> **Чем этот алерт не является.** Он ловит *накапливающийся* backlog, а не отдельный медленный
> файл. Квантиль — не окно `rate(...[10m])`, а мгновенное значение из скользящего окна Micrometer
> (`distributionStatisticExpiry`, по умолчанию 2 минуты): через две минуты без новых записей серия
> обнуляется. При живом backlog `SpillReplayService` реплеит каждые `onec.log.spill.replay-interval-seconds`
> (30 с по умолчанию), окно не пустеет и `for: 15m` выдерживается. Одиночные редкие медленные файлы дадут
> пик на графике, но алерта не будет — это ожидаемо, искать «почему p95 = 7 с, а алерт молчит» не
> нужно. Метка `quantile="0.95"` попадает в алерт; для Alertmanager-группировки она безвредна,
> убрать — `max without (quantile) (...)`.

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

## OnecLogThreadStarvation

**Severity:** warning
**Что случилось:** Producer блокируется на полной очереди с высоким rate, но writers почти не экспортируют события. Симптом virtual-thread pinning.
**Симптомы в Grafana:** Queue Blocked (rate) высокий; Events Exported (rate) низкий; CPU usage близко к 100%.

Алерт считается **на экспортёр**: обе стороны свёрнуты к `(job, instance, exporter)`, поэтому
экспорт одного экспортёра в несколько бэкендов суммируется, а `queue_blocked` (только `exporter`)
и `events_exported` (`destination`+`exporter`) сравниваются на общем наборе меток.

**Проверка:**
```bash
# Сырые счётчики по экспортёру из алерта
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep -E 'onec_log_(queue_blocked|events_exported)_total\{.*exporter="<exporter>"'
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

## OnecLogCircuitBreakerRejecting

**Severity:** warning
**Что случилось:** Circuit breaker хранилища одного экспортёра отвергает его запись: после
`circuit-breaker-failure-threshold` учтённых неудач подряд он разомкнулся и не пускает вызовы к хранилищу.
Отвергнутый батч уходит в спилл, а без спилла теряется — тогда горит и [OnecLogEventsLost](#oneclogeventslost).
Метки `destination`, `exporter`, `qualifier` называют экспортёр (#115).
**Симптомы в Grafana:** Circuit Breaker State — у экспортёра красные (OPEN) и оранжевые (HALF_OPEN) полосы;
Circuit Breaker Calls (rate) — ненулевые `rejected` и `failure`.

Когда горит, по замеру promtool (`dev/prometheus/tests/storage_test.yml`, сетка 15 с): через 5 минут после первого
отвергнутого вызова, пока такие вызовы идут хотя бы раз в 4 минуты; гаснет примерно через 4,5 минуты после
последнего. Единичный отвергнутый вызов его не поднимает. Не поднимают и отвергнутые вызовы раз в 5 минут и реже: у
ИБ, которая пишет так редко, сбой хранилища виден только по спиллу или потере.

Отвергается только свежая запись: replay буфера не зовёт хранилище, пока circuit breaker в OPEN, и проигрывает файлы
по одному. Поэтому два случая, когда гейдж состояния часами не `0`, алерт не поднимают:
- OPEN на простаивающем экспортёре. Из OPEN circuit breaker выходит только на вызове, таймера нет (ADR-0009), и без
  записей гейдж показывает `1` и после того, как хранилище ожило;
- HALF_OPEN у Loki, Alloy и VictoriaLogs, когда хранилище отвечает 4xx на батч из буфера (ADR-0009).

**Проверка:**
```bash
# состояние и вызовы circuit breaker экспортёра; NaN в state — сессии сейчас нет
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_circuit_breaker_(state|calls_total)\{.*exporter="<ИБ>"'
# есть ли у экспортёра буфер спилла и теряются ли события
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_(spill_pending_files|events_lost_total)\{.*exporter="<ИБ>"'
```

**Действия:**
1. Проверить доступность хранилища по его health-URL и `/actuator/health`.
2. С буфером спилла батчи не теряются: после восстановления хранилища replay их проиграет —
   [OnecLogSpillStarted](#oneclogspillstarted). Без буфера события теряются —
   [Метрика lost](#метрика-lost-безвозвратная-потеря-не-дубликаты).
3. Если хранилище отвечает, а circuit breaker размыкается снова, искать в логах экспортёра причину неудач записи.
   Circuit breaker учитывает любую неудачу записи, кроме ответов 4xx (без 408 и 429) у Loki, Alloy и VictoriaLogs
   (ADR-0009).

**Rollback:** не требуется.

---

## OnecLogCursorFailures

**Severity:** warning
**Что случилось:** `CursorWatermarkPersister` больше 5 минут подряд не может сохранить курсор для хранилища `destination` (#146). Запись самих событий при этом может продолжаться: экспортёр держит последний водяной знак в памяти и повторяет сохранение каждые 5 с. Потери данных нет, но при перезапуске процесса или сессии все события после последнего сохранённого курсора будут перечитаны (дубли, объём которых растёт со временем).
**Симптомы:** счётчик `onec_log_cursor_failures_total{destination}` устойчиво растёт; в журнале сервера раз в 30 с появляются строки WARN персистера с MDC конкретной ИБ.

**Проверка:**
```bash
# сбои курсора по бэкендам (серия пре-сидится нулём с первой сессии)
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep '^onec_log_cursor_failures_total'
# проверить, лежит ли всё хранилище (спилл / CB) или только подсистема курсора
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep -E '^onec_log_(events_spilled_total|circuit_breaker_calls_total\{.*outcome="rejected")'
# конкретная ИБ и причина отказа — в WARN персистера (MDC exporterId / databaseName)
journalctl -u 1cexporter -n 500 | grep -i "cursor"
```

**Действия:**
1. Если одновременно горят [OnecLogSpillStarted](#oneclogspillstarted) или [OnecLogCircuitBreakerRejecting](#oneclogcircuitbreakerrejecting) на том же `destination` — недоступно всё хранилище, разбирать его по соответствующему разделу.
2. Если горит только `OnecLogCursorFailures`, а события пишутся — проверять именно хранилище курсора:
   - **ClickHouse:** права на запись и состояние таблицы курсоров.
   - **Elasticsearch / OpenSearch:** не переведён ли индекс курсоров в read-only (`cluster.blocks.read_only_allow_delete`) и нет ли конфликта маппинга (HTTP 409 при условной записи страгглера сюда не попадает).
   - **Logstash / Loki / Alloy / VictoriaLogs / File:** свободное место и права на каталог файлового курсора (`ONEC_LOG_<TYPE>_CURSOR_FILE_PATH`).
3. После устранения причины персистер сохранит отложенный водяной знак на ближайшем тике (5 с), и алерт погаснет в течение ~5 минут без перезапуска.

**Rollback:** не требуется.

---

## OnecLogExportersFailing

**Severity:** warning
**Что случилось:** Хотя бы один экспортёр больше 5 минут в отказе: работа есть, события из информационной базы в хранилище не идут, и причина известна. События не теряются — они остаются в `.lgp` и доедут после починки.
**Симптомы в Grafana:** Exporters Failing > 0 в строке Manager; Exporter Errors растёт.

**Проверка:**
```bash
# сколько экспортёров в отказе, кто именно и почему
curl -s -u admin:password http://HOST:8080/api/status | \
  jq '{failingExporters, failing: [.exporters[] | select(.status == "ERROR") | {name, key, lastError}]}'
```

**Действия:** по тексту причины — раздел [Данные из информационной базы не приезжают](#данные-из-информационной-базы-не-приезжают). Если перед записью отказа в журнале строка `Resolving the references of the event at position … broke` — не читается `1Cv8.lgf`: раздел [Сбой чтения `1Cv8.lgf`](#сбой-чтения-1cv8lgf).

**Rollback:** не требуется.

---

## OnecLogClusterReadFailed

**Severity:** warning
**Что случилось:** У одного или нескольких наблюдателей каталога кластера последнее чтение или разбор `1CV8Clst.lst` завершились ошибкой (#162). Наблюдатель при этом жив (`watchersDead` не растёт) и держит прежний снимок: уже работающие экспортёры продолжают писать, но добавленные и удалённые информационные базы кластера не подхватываются до исправления файла.
**Симптомы:** деталь `watchersReadFailed` в `/actuator/health` (`components.exporters.details.watchersReadFailed`), поле `watchersReadFailed` в `/api/status`, жёлтый баннер на дашборде и гейдж `onec_log_manager_watchers_read_failed > 0`.

**Проверка:**
```bash
curl -s -u admin:password http://HOST:8080/actuator/health | jq '.components.exporters.details'
# конкретный каталог и причина разбора/чтения — в журнале сервера
journalctl -u 1cexporter -n 500 | grep "Failed to read info bases from"
```

**Действия:**
1. Найти проблемный каталог в строках ERROR `Failed to read info bases from <path>`.
2. Проверить доступность и права на `1CV8Clst.lst`, а также целостность скобочной структуры файла.
3. После исправления и сохранения `1CV8Clst.lst` наблюдатель автоматически перечитает файл, снимет `watchersReadFailed` / гейдж и подхватит изменения состава кластера без перезапуска сервера.

**Rollback:** не требуется.

---

## OnecLogParserDataDropped

**Severity:** critical
**Что случилось:** Парсер встретил узел журнала больше лимита буфера (10 МБ) и сбросил накопленные символы узла, чтобы не уронить процесс по памяти. Узел — в `.lgp` или, с 2.9, в словаре `1Cv8.lgf` (#147): у `.lgp` метка `file` — имя файла, у `.lgf` — полный путь к нему. Символы потеряны безвозвратно, а экспорт стоит: каждая следующая сессия упирается в тот же узел. Алерт горит час после последнего сброса. Провал возможен в двух случаях. Попытка дольше часа (очень большой архив в режиме `onec.log.load-archive`) гасит алерт до следующей попытки. После рестарта процесса алерт может пропустить одну попытку — если до рестарта сброс был ровно один и больше часа назад: новый процесс заводит счётчик с тем же значением, и роста не видно.
**Симптомы в Grafana:** панели нет; счётчик `onec_log_parser_data_dropped_characters_total` (метка `file`) и `onec_log_parser_errors_total{reason="oversized"}`.

**Проверка:**
```bash
# какие файлы и сколько символов потеряно
curl -s -u admin:password http://HOST:8080/actuator/prometheus | \
  grep '^onec_log_parser_data_dropped_characters_total'
```

Ложное срабатывание возможно после дыры в данных самого Prometheus на час и больше (простой,
потеря его хранилища): ряд, которого он час не видел, выглядит только что появившимся, даже если
сброс был давно. Сброс свежий, если WARN `Discarded N buffered characters in file <path>` есть в
логе за последний час; если нет — алерт ложный и гаснет сам не позже чем через час.

**Действия:** раздел «`onec_log_parser_data_dropped_characters_total` > 0: узел журнала больше
лимита буфера» ниже. `OnecLogExportersFailing` при этом горит не всегда: в режиме архива сессия
доходит до узла через весь журнал перед ним, и гейдж отказов мигает
([слепое пятно гейджа](#слепое-пятно-гейджа)).

**Rollback:** не требуется.

---

## OnecLogParserReferencesMissing

**Severity:** warning
**Что случилось:** При разборе журнала парсер массово не находит ссылки типа `type` (`users`, `computers`, `applications`, `events`, `metadata`, `servers`, `main_ports`, `add_ports`) в словаре `1Cv8.lgf` (не меньше 10 промахов за 15 минут в течение 5 минут, #154). События не теряются, но уходят в хранилище с пустым значением соответствующего поля. Единичные промахи бывают и у исправной ИБ (например, после «Сократить журнал») и порогом отсекаются.
**Симптомы:** счётчик `onec_log_parser_references_missing_total{file, type}` резко растёт; в журнале сервера появляются строки WARN `Reference <тип> <номер> is not in <путь к 1Cv8.lgf>` (одна строка на первое событие с каждой уникальной отсутствующей ссылкой).

**Проверка:**
```bash
# какие файлы .lgf и типы ссылок дают промахи
curl -s -u admin:password http://HOST:8080/actuator/prometheus \
  | grep '^onec_log_parser_references_missing_total'
# первые события по каждой отсутствующей ссылке
journalctl -u 1cexporter -n 500 | grep "is not in"
```

Ложное срабатывание возможно после дыры в данных Prometheus дольше часа: старый ряд со значением ≥ 10 временно выглядит новым. Сверка — наличие свежих строк WARN `Reference … is not in` за последние 15 минут.

**Действия:**
1. Проверить целостность и актуальность `1Cv8.lgf` по пути из метки `file` (не был ли словарь усечён, подменён копией от другой ИБ или очищен отдельно от `.lgp`).
2. Убедиться, что файл `1Cv8.lgf` не перегенерировался администратором 1С при активных старых `.lgp`.
3. Если словарь повреждён — восстановить `1Cv8.lgf` из резервной копии (или дождаться ротации старых `.lgp`, если расхождение вызвано штатным сокращением журнала).

**Rollback:** не требуется.

---

## Данные из информационной базы не приезжают

Симптом один, причин за ним несколько, и отказ экспортёра — только одна из них. Термины — в
[`GLOSSARY.md`](../GLOSSARY.md): **отказ экспортёра**, **пауза повторной попытки**, **выход цикла
экспортёра**.

### С чего начать

| Что видно | Что это | Куда смотреть |
|---|---|---|
| Строка экспортёра на дашборде «Ошибка», под именем — текст причины; плашка «Ошибка экспорта»; плитка «В отказе» больше нуля | отказ экспортёра | [ниже](#где-смотреть-причину) |
| «Активен», скорость 0, «В отказе» — 0 | одно из трёх, и отказом не считается ни одно: экспортировать нечего (журнал не пополняется); путь ждёт слота — непрочитанный журнал одновременно выгружают не больше `onec.log.exporter.max-concurrent-exporters` (3) путей; бэкенд недоступен на записи — экспортёр пишет в буфер спилла, а без него теряет события | слот: `onec_log_exporter_admission_waiting` больше нуля — столько путей ждут; бэкенд: `onec_log_events_spilled_total` и circuit breaker — [OnecLogSpillStarted](#oneclogspillstarted); растёт плитка «Ошибки» (это потерянные события, а не отказы) — [Метрика lost](#метрика-lost-безвозвратная-потеря-не-дубликаты) |
| Строки экспортёра нет | живого цикла и отказа у него нет: остановлен через `POST /api/exporters/stop`, регистрация выключена или удалена, база ушла из состава кластера | страница экспортёров: остановленный ключ виден в карточке регистрации в «Остановлены вручную», рядом кнопка «Запустить» |
| Новая база кластера не экспортируется, удалённая — не останавливается | состав кластера не обновляется: наблюдение за каталогом кластера потеряно (деталь `watchersDead` в `/actuator/health`, конкретный каталог — в журнале сервера) или `1CV8Clst.lst` не читается/не разбирается (деталь `watchersReadFailed` в `/actuator/health`, поле `watchersReadFailed` в `/api/status`, алерт `OnecLogClusterReadFailed`) | [OnecLogClusterReadFailed](#oneclogclusterreadfailed), [Наблюдатели файлов](#наблюдатели-файлов-гибель-и-лимит-inotify) |
| Регистрация на странице экспортёров «Ошибка» (и строка ошибки на дашборде) с причиной синхронного отказа запуска | несостоявшийся запуск регистрации: экспортёров не завелось, отказывать нечему (например, каталога папки кластера ещё нет). Ревайвал повторяет попытку подъёма раз в `exporter-revival-interval-ms` и снимает ошибку сам, как только каталог появится (#97) | причина на карточке регистрации и в `/api/status`; деталь `failedRegistrations` в `/actuator/health`; при автостарте — `Failed to auto-start folder exporter '<папка>'` в журнале |
| Бейдж канала статуса «Нет связи» или «Сеанс завершён» | данные на экране устарели, об экспорте они ничего не говорят. «Опрос» — не авария: данные идут, только реже | подсказка на бейдже |

### Где смотреть причину

- **Дашборд.** Статус «Ошибка» и текст причины в строке экспортёра. Плашка «Ошибка экспорта»
  вверху — причина одного из отказавших, с именем базы и хвостом «(ещё N в отказе)»; кого показать,
  решает имя, поэтому текст не прыгает при обновлении. Плитка «В отказе» — сколько их.
- **Страница экспортёров** (её данные — только роль ADMIN). Та же причина в карточке регистрации;
  у папки кластера — сгруппированная по тексту, с именами баз. Регистрация в статусе «Ошибка», если
  отказал хотя бы один её экспортёр.
- **`GET /api/status`** (роль USER). `exporters[].status` — `ERROR`, `exporters[].lastError` —
  причина (имя поля историческое), `failingExporters` — сколько. Подробнее —
  [API.md](API.md#get-apistatus).
- **Журнал сервера.** Появление причины — ERROR со стектрейсом, повтор той же причины — одна строка
  WARN, смена причины — снова полная запись:
  ```
  ERROR ... Failed to execute EventLogExporter for database: <база>
  ERROR ... Configuration error for exporter <база>: <сообщение>
  ERROR ... Exporter task for <ключ> terminated unexpectedly
  WARN  ... Exporter <ключ> of <база> is still failing: attempt <N> in a row since <момент>, next attempt in <сек> s: <причина>
  ```
  Вторая строка — ошибка конфигурации: её стектрейс ничего не добавляет, и он не пишется; в ней
  только сообщение исключения, без имени класса. Третья — редкий отказ на запуске цикла
  экспортёра, ещё до сессии; стектрейс при ней.
  В журнале причина **сырая** и может нести строку подключения с паролем; на экраны и в API она
  приходит замаскированной. В тикеты копируйте причину с экрана или из API, а не из журнала.

Причина живёт в памяти сервера. После перезапуска она появляется с первой же попыткой — автостарт
делает её сразу, — но серия начинается заново: счёт попыток обнуляется, пауза снова с 5 с.

### Конфигурация или бэкенд

Причина — это класс и сообщение самой глубокой причины, у которой есть собственное сообщение;
обычно это корневое исключение. По её началу:

| Причина | Что сломано | Что делать |
|---|---|---|
| `ConfigurationException: Storage not found: <id>`, `… No active storage configured …`, `… Unsupported storage type: …` | конфигурация не разрешается: хранилище удалено, активное не выбрано, тип неизвестен. Цикл экспортёра выходит, повторную попытку делает ревайвал раз в минуту | вернуть или выбрать хранилище, перепривязать регистрацию |
| `IllegalArgumentException: <тип> does not support API_KEY authentication …`, `… node host is not specified`, `… bearerToken is not set`, `… non-positive responseTimeout …`, `… hosts are not specified`, `Connection string is not specified` | хранилище отвергло свои настройки при создании | исправить настройки хранилища |
| сетевое исключение у экспортёра в ClickHouse, например `HttpHostConnectException: Connect to http://<хост>:<порт> failed: Connection refused (connect failed)` | ClickHouse недоступен: хранилище подключается уже при создании | бэкенд — сеть, адрес, учётные данные |
| `ExportConnectionException: Timed out after 5s reading event log position` у экспортёра в Elasticsearch или OpenSearch | узел недоступен: ES/OS подключаются на чтении курсора в начале сессии — [подробнее](#elasticsearch-и-opensearch-недоступные-на-старте-сессии) | бэкенд |
| исключение ввода-вывода у экспортёра в File, например `AccessDeniedException: <каталог>` | каталог вывода не удалось создать при создании хранилища: права, место, путь | каталог вывода хранилища (`output-directory`) и права на него |

Причина `OversizedNodeException: Pending data exceeded max size …` — не конфигурация и не бэкенд:
это узел журнала больше лимита буфера — в `.lgp` или в `1Cv8.lgf`, какой файл, называет WARN
`Discarded N buffered characters in file <путь>`, — и каждая сессия падает на нём: в обычном режиме —
сразу после открытия журнала, в режиме архива — перечитав всё, что перед ним. Что делать — раздел
«`onec_log_parser_data_dropped_characters_total` > 0: узел журнала больше лимита буфера».

Бэкенд, упавший посреди работающей сессии, отказом не становится ни у одного хранилища, пока сессия
не перезапустится: неудачная запись уходит в спилл или в потери (вторая строка таблицы
[«С чего начать»](#с-чего-начать)). Перезапускает сессии, например, сохранение `config.json` — и
на старте новой экспортёры в ClickHouse и ES/OS откажут, как описано выше. Logstash, Loki, Alloy и
VictoriaLogs подключаются только при записи, поэтому отказом их недоступность не становится и на
старте.

Вторичный признак — колонка «Последний». Пустая — экспортёр ничего не записал **с момента
старта сервера**: ни разу не писавший чаще сломан в настройках, писавший и переставший — чаще
упёрся в бэкенд. После перезапуска сервера колонка пуста у всех, поэтому решает текст причины.

### Сбой чтения `1Cv8.lgf`

Перед записью отказа — строка конвертера с позицией и файлом события, на ссылках которого чтение
словаря `1Cv8.lgf` сломалось (с 2.9, #147, ADR-0017):

```
ERROR ... Resolving the references of the event at position <позиция> of file '<файл>' broke: <класс>: <сообщение>; the session fails and the event is read again
ERROR ... Failed to execute EventLogExporter for database: <база>
```

Ссылки события — пользователя, компьютер, приложение, метаданные — конвертер берёт из `1Cv8.lgf`. Если
словарь прочитать не удалось, дело не в событии, а в файле или окружении. Курсор стоит прямо перед
событием: всё прочитанное до него записано, а само событие перечитает следующая сессия — и снова
откажет на нём, пока причину не устранят. Потери нет: `onec_log_converter_failures_total` не растёт,
горит `OnecLogExportersFailing`, а не `OnecLogConverterFailures`. Ядовитой записью событие не
становится: пропуск его не вылечит, следующее событие со ссылкой, которой нет в кеше, сломалось бы так
же.

В строке конвертера — непосредственная причина, обычно `LogParseException` с путём к словарю; на
экране — самая глубокая причина с собственным сообщением:

| Причина на экране | Что сломано | Что делать |
|---|---|---|
| `LogFileNotFoundException: Cannot find "1Cv8.lgf" at path: <путь>` | словаря нет: каталог журнала переносят, восстанавливают или очищают | вернуть `1Cv8.lgf` в каталог журнала. На старте сессии та же причина приходит без строки конвертера: читатель журнала открывает словарь первым |
| исключение ввода-вывода (`IOException` и его наследники) или `LogParseException: Failed to initialize stream for LGF file: <путь>` | файл не читается: права, диск, блокировка | права процесса на файл, диск |
| `OversizedNodeException: Pending data exceeded max size …` | хвост `1Cv8.lgf` — узел, который не закрывается, больше лимита буфера | раздел «`onec_log_parser_data_dropped_characters_total` > 0: узел журнала больше лимита буфера» |
| `IllegalStateException: LgfReader is disposed` или исключение стороннего поставщика ссылок | дефект | issue со стектрейсом из записи отказа |

После починки экспортёр поднимется сам после паузы, или сразу — явным стартом (раздел
[Повторные попытки](#повторные-попытки)).

До 2.9 такие сбои шли каналом битой записи: WARN `Failed to convert event … : Failed to resolve
references` или `I/O error while reading LGF file`, ERROR `Unexpected error converting event`, рост
`onec_log_converter_failures_total`, событие пропущено, курсор за ним. После переросшего узла `.lgf` так
терялось каждое следующее событие со ссылкой, которой нет в кеше, до конца сессии.

Ссылка, которой нет в `1Cv8.lgf`, сбоем не считается (с 2.9, #152): событие пишется с пустым значением
этой ссылки, экспорт не стоит. Видно это по WARN — на первое событие с этой ссылкой, а не на каждое, —
и счётчику `onec_log_parser_references_missing_total{file, type}`, который растёт на каждое такое
событие:

```
WARN ... Reference <тип> <номер> is not in <путь>: the events that carry it are written with an empty value. ...
```

Такие ссылки бывают и у исправного журнала — например, после «Сократить журнал» 1С сама показывает
события без пользователя и метаданных. Много разных ссылок подряд, особенно новых, — повод проверить
`1Cv8.lgf`: файл с недописанным хвостом меньше лимита буфера выглядит именно так. Алерта на счётчик
пока нет (#154).

### Отказ с причиной `Error`

Причина начинается с имени `Error` — `NoClassDefFoundError`, `UnsatisfiedLinkError`,
`ExceptionInInitializerError`, `StackOverflowError` — или это обёртка
`EventLogExporterException: … broke on …; the session fails`. Сломан не бэкенд и не конфигурация, а код
или его окружение (с 2.9, #134, ADR-0013). Какая часть сессии сломалась, называет строка журнала перед
записью отказа: `Writer thread for … stopped` — запись, `Cursor watermark persister for … stopped` —
сохранение курсора, `Converting the event at position … broke` — конвертация события (обе ниже). По
этой строке сюда относятся и отказы, причина которых не `Error`: прерывание потока, сбой логгера, у
записи — исключение мимо слоя повторов.

Сессия, в записи которой случился `Error`, отказывает. Батч, на котором сломалась запись, остаётся перед
курсором: следующая сессия его перечитает, потери нет, события учтены в
`onec_log_events_discarded_total{reason="in_flight"}`. В журнале — строка потока записи и, следом,
полная запись отказа. Со спиллом им предшествует строка декоратора, тоже без стектрейса, — если `Error`
пришёл через future (Loki со Snappy, ниже); брошенный прямо из вызова записи (Logstash) декоратор не
видит, и его строки нет:

```
ERROR ... Write failed with an Error, <N> items not spilled: <класс>: <сообщение>
ERROR ... Writer thread for <хранилище> stopped: <класс>: <сообщение>; the session fails
ERROR ... Failed to execute EventLogExporter for database: <база>
```

У `Error` без сообщения (`StackOverflowError`) причина на экране — обёртка
`EventLogExporterException: Writing to <хранилище> broke on StackOverflowError; the session fails`.
Если `Error` случился вне записи — при чтении журнала, на старте сессии, — строки потока записи нет:
есть только запись отказа, а при конвертации события — ещё и строка конвертера (ниже).

Пример — Loki с `onec.log.loki.protobuf-enabled=true` (Protobuf + Snappy) на платформе, где нет
нативной части библиотеки Snappy: первая сессия даёт `UnsatisfiedLinkError` или
`ExceptionInInitializerError`, каждая следующая —
`NoClassDefFoundError: Could not initialize class org.xerial.snappy.Snappy`. `Error` здесь случается
при сборке запроса, до отправки, и доходит до экспортёра сам.

`Error`, которым кончился асинхронный HTTP- или bulk-запрос (HTTP-хранилища, Elasticsearch/OpenSearch),
с #129 тоже не повторяется, не заворачивается в исключение хранилища и не спиллится: сессия отказывает
на нём так же, как на синхронном `Error`. Обычным сбоем хранилища остаётся только `Error`, который
стороннее хранилище само завернуло в своё исключение.

Если сломалось сохранение курсора (с 2.9, #138, ADR-0015), строка — от персистера курсора:

```
ERROR ... Cursor watermark persister for <хранилище> stopped: <класс>: <сообщение>; the session fails
ERROR ... Failed to execute EventLogExporter for database: <база>
```

Причина на экране — по тому же правилу, что у записи: сам `Error`, а у `Error` без сообщения — обёртка
`EventLogExporterException: Saving the cursor for <хранилище> broke on <класс>; the session fails`.
Так же отказывает сессия, если поток персистера прервали или в нём упал логгер. У прерывания сообщения
обычно нет, и на экране обёртка `… broke on InterruptedException`; у сбоя логгера — его собственные
класс и сообщение.

Курсор стоит там, где его оставило последнее сохранение: следующая сессия перечитает всё, что
записано после него, — это дубли, а не потеря. События, которые после гибели персистера не взяли ни
хранилище, ни спилл, учтены в `onec_log_events_discarded_total{reason="cursor_held"}`, а не в
`lost`. `onec_log_cursor_failures_total` гибель не считает. `Error`, который Elasticsearch/OpenSearch
заворачивают в своё исключение, — обычная неудача сохранения: растёт `onec_log_cursor_failures_total`,
сохранение повторяется. До 2.9 поток персистера умирал молча: сессия писала дальше, курсор не
сохранялся до рестарта, а потери после гибели засчитывались в `lost`.

Если сломалась конвертация события (с 2.9, #140, ADR-0016) — чаще всего разрешение его ссылок из
`1Cv8.lgf`, — строка от конвертера, с позицией и файлом события:

```
ERROR ... Converting the event at position <позиция> of file '<файл>' broke: <класс>: <сообщение>; the session fails and the event is read again
ERROR ... Failed to execute EventLogExporter for database: <база>
```

Причина на экране — сам `Error`, без обёртки, а у `Error` без сообщения — имя его класса. Курсор стоит
прямо перед событием: всё прочитанное до него записано, а само событие перечитает следующая сессия — и
снова откажет на нём, пока причину не устранят. Потери нет: `onec_log_converter_failures_total` не
растёт, в обычном режиме горит не `OnecLogConverterFailures`, а `OnecLogExportersFailing`. В режиме
архива (`onec.log.load-archive=true`) курсор не читается, каждая сессия перечитывает журнал до события
(повторно отправляя всё, что лежит перед ним) и отказывает только там — это попадает в
[слепое пятно гейджа](#слепое-пятно-гейджа), отдельного алерта на такой случай нет (#150). Ядовитой
записью такое событие не становится: `Error` говорит о среде или о `.lgf`, а не о событии, и пропуск его
не вылечит. До 2.9
`Error` из разрешения ссылок становился битой записью: WARN `Failed to convert event … : Failed to
resolve references`, рост `onec_log_converter_failures_total`, событие пропущено, курсор за ним. Сбой
разрешения ссылок, который не `Error`, — строка `Resolving the references of the event … broke`: раздел
[Сбой чтения `1Cv8.lgf`](#сбой-чтения-1cv8lgf).

**Что делать.** `Error` детерминирован и сам не пройдёт: каждая попытка после паузы упадёт так же.
Чините поставку — недостающая библиотека, версия JVM, платформа — или обойдите сломанное место: у
Loki — `onec.log.loki.protobuf-enabled=false` (JSON + GZIP). После починки экспортёр поднимется сам
после паузы, или сразу — явным стартом (раздел [Повторные попытки](#повторные-попытки)).
`OutOfMemoryError` сюда не доходит: процесс запускается с `-XX:+ExitOnOutOfMemoryError` и при
нехватке памяти перезапускается целиком.

Если причина не `Error` — прерывание потока, сбой логгера, у записи — исключение мимо слоя повторов, —
поставку чинить не нужно. Прерывание потока записи или персистера приходит только от кода, который на
этом потоке работает, — хранилища или его курсора. Сбой логгера приходит из системы журналирования —
её настройки или подключённых к ней расширений. Экспортёр повторит попытку после паузы сам. Если отказ
повторяется с той же причиной, приложите к issue стектрейс из записи отказа
(`Failed to execute EventLogExporter …`).

Если `Error` вызывают данные конкретного батча или `.lgf`, экспортёр стоит в отказе, пока его не
разберут: пропуска батча или события нет — это цена того, что `Error` не теряет события (ADR-0013,
ADR-0016).

До 2.9 `Error` в записи сессию не ронял. Брошенный хранилищем прямо из вызова записи — так бывает у
Logstash, — он молча останавливал поток записи: экспортёр «Активен», скорость 0, в отказе не числится,
а слот `max-concurrent-exporters` занят навсегда. Сообщённый через future — так у Loki со Snappy, —
он повторялся и терял каждый батч: росли `onec_log_events_lost_total` и строки
`Failed to write batch after N attempt(s)`.

### Elasticsearch и OpenSearch, недоступные на старте сессии

ES/OS подключаются не при создании хранилища, а при чтении курсора в начале сессии, поэтому
недоступный узел даёт отказ на чтении курсора:

- причина на экране зависит от того, как узел недоступен:
  - узел отказывает в соединении (порт закрыт, служба остановлена) — неудача подключения,
    `ElasticSearchStorageException: Failed to connect to any of 1 ElasticSearch nodes (<индекс>)`
    (у OpenSearch — `OpenSearchStorageException … OpenSearch nodes`). Какой узел и почему — в журнале,
    в строках WARN клиента, например
    `Failed to connect to http://<хост>:<порт>: java.net.ConnectException: Connection refused`;
  - узел принимает соединение и молчит — `ExportConnectionException: Timed out after 5s reading
    event log position` (5 с — `onec.log.reading-timeout`);
- попытка экспортёра длится одну попытку подключения — один проход по узлам без пауз (с #122,
  ADR-0010): на узле, отказавшем в соединении, мгновение, на молчащем — до 5 с чтения курсора,
  после которых закрытие хранилища обрывает клиента, а не ждёт его. Первый отказ виден сразу после
  старта сессии; дальше, пока сбой продолжается, экспортёр в отказе без провалов: статус «Ошибка»,
  причина на экране, плитка «В отказе» и гейдж держатся, как у отказа конфигурации. До #122
  подключение шло циклом из 10 попыток, и попытку экспортёра всегда кончал таймаут чтения курсора —
  через 5 с. До исправления #114 попытка длилась около 40 секунд: к 5 с чтения курсора добавлялись
  35 с закрытия хранилища (`onec.log.shutdown.graceful-timeout-sec` + `force-timeout-sec`), которое
  ждало конца цикла подключения, а остановка сервера во время сбоя уходила в forced shutdown;
- появление причины — полный ERROR со стектрейсом, повтор той же причины — строка WARN.

Если узел отвечает, а отказывает само чтение курсора — например, нет прав на индекс курсора или
кластер отвечает 5xx, — причина на экране эта ошибка, без таймаута: см. «Апгрейд 2.8 → 2.9:
недоступный ES/OpenSearch на старте роняет экспортёр».

Что делать — то же, что с недоступным бэкендом.

### Повторные попытки

Экспортёр в отказе повторяет попытку через паузу, которая растёт до
`onec.log.exporter.max-restart-delay-sec` (300 с); как она считается —
[пауза повторной попытки](CONFIGURATION.md#пауза-повторной-попытки).

Исправили настройку хранилища или сохранили `config.json` (при включённом экспорте) — сервер сам
снимает паузу повторной попытки и сбрасывает серию у затронутых отказавших экспортёров: живые
циклы просыпаются без ожидания прежней паузы (не раньше базового `restart-delay-sec`), а
экспортёры с вышедшим циклом поднимаются сразу, не дожидаясь минутного тика ревайвала.

Если нужно повторить попытку для одного отказавшего экспортёра досрочно (например, бэкенд поднялся
сам, и настройки никто не менял), не перезапуская остальные экспортёры регистрации:

- **в интерфейсе:** на странице экспортёров нажмите значок ▶ «Повторить попытку сейчас» рядом с
  отказавшей базой в карточке регистрации;
- **через API:** выполните явный старт с ключом экспортёра (`key` из `/api/status`, роль ADMIN):

```bash
curl -s -u admin:password -X POST http://HOST:8080/api/exporters/start \
  -H 'Content-Type: application/json' -d '{"key": "<key>"}'
```

Если цикл экспортёра жив и ждёт паузу, ответ — `retryBroughtForward: true` при `started: false`
(«Exporter was waiting for its retry pause; the retry was brought forward»): это успех, попытка
запущена досрочно (в интерфейсе показывается зелёным сообщением). Если попытка идёт прямо сейчас
(у ES/OS — те самые 5 секунд чтения курсора), ускорять нечего: ответ — `started: false` без
`retryBroughtForward` («No exporter started for this key»), но серия всё равно сброшена, и после
неудачи этой попытки пауза снова начнётся с 5 с.

### Метрики и алерт

- `onec_log_manager_exporters_failing` — гейдж без меток, сколько экспортёров в отказе прямо
  сейчас. То же число, что плитка «В отказе» и `failingExporters` в `/api/status` и в
  `/actuator/health`. Алерт `OnecLogExportersFailing`: `onec_log_manager_exporters_failing > 0`
  дольше 5 минут; `for` пережидает правку хранилища оператором.
- `onec_log_manager_exporters_errors_total` — неудачные попытки экспортёров, растёт на каждой. Кто
  именно — не скажет: меток у него нет, имена и причины — в `/api/status`.

#### Слепое пятно гейджа

Причина снимается, как только очередная сессия дошла до работы — прочитала курсор и открыла на нём
журнал. Отказы конфигурации, конструктора хранилища и чтения курсора, включая недоступные ES/OS,
случаются раньше этой точки: ряд держится без провалов, и алерт их ловит.

Отказать может и сессия, уже дошедшая до работы. Известные случаи — узел журнала больше лимита
буфера, причина `OversizedNodeException: Pending data exceeded max size …` (раздел
«`onec_log_parser_data_dropped_characters_total` > 0» ниже), и `Error` конвертера (#140, #150). В обычном режиме каждая сессия
падает на них сразу после открытия журнала, поэтому причина снята лишь на мгновение: гейдж её
практически держит, и алерт срабатывает. В режиме архива (`onec.log.load-archive=true`) курсор не
читается: сессия читает журнал с начала и доходит до проблемного места через всё, что перед ним (каждая
попытка повторно отправляет в хранилище всё, что лежит до него), — это слепое пятно ниже. Для
переросшего узла есть свой алерт [OnecLogParserDataDropped](#oneclogparserdatadropped); для `Error`
конвертера в режиме архива отдельного алерта нет. В
логе каждая попытка — полная запись ERROR со стектрейсом, а не строка повтора: после дошедшей до
работы сессии отказ считается новым появлением причины.

Слепое пятно остаётся для отказа спустя заметное время после того, как сессия дошла до работы,
повторяющегося в каждой сессии: причина видна только на время паузы, гейдж мигает, `for` не
набирается, и алерт молчит. На потолке паузы — 300 с, столько же, сколько `for`, — исход зависит от
фазы скрейпа. Известные пути к такому отказу — узел журнала больше лимита буфера в режиме архива
(его ловит `OnecLogParserDataDropped`) и `Error` конвертера в режиме архива (#150, отдельного алерта
нет). Для путей без отдельного алерта опора — счётчик ошибок: он растёт на каждой попытке (запасное
условие ниже держится, пока неудачная сессия короче полутора минут; длинная сессия в режиме архива
может выходить за этот порог). Условие — три неудачные попытки за 20 минут:

```promql
increase(onec_log_manager_exporters_errors_total[20m]) >= 3
```

На ряде с неудачной сессией около 40 с и паузами от 5 до 300 с условие загорается к 3-й минуте
сбоя, держится без провалов и на потолке паузы, где попытка идёт раз в 5–6 минут, и гаснет через
8–9 минут после последней неудачной попытки; одна-две неудачные попытки его не зажигают. Эти
четыре свойства закреплены тестом promtool
[`dev/prometheus/tests/manager_errors_condition_test.yml`](../dev/prometheus/tests/manager_errors_condition_test.yml).
При подборе условия, вне теста, замерено ещё: окно короче (15 минут) или порог выше (4 попытки) на
потолке мигают, а само условие держится, пока неудачная сессия короче полутора минут.

Условие срабатывает и на устойчивом отказе — вместе с `OnecLogExportersFailing`; его ценность там,
где тот молчит. Счётчик общий на экземпляр: три единичных сбоя разных экспортёров за 20 минут его
тоже зажгут.

### Что здесь нормально

- **`/actuator/health` остаётся `UP`** при любом числе отказов, и чинить это не нужно: `DOWN` из-за
  настройки одного экспортёра сделал бы контейнер unhealthy, и оркестратор перезапустил бы его
  вместе с работающими экспортёрами. Число отказов — в детали `failingExporters`, подробнее —
  [API.md](API.md#actuator-endpoints).
- **Экспортёр в отказе может одновременно числиться среди «Читают»**: его цикл жив, он ждёт паузу и
  повторяет попытку. «В отказе» — срез, а не отдельная корзина.
- **«Читают» + «В очереди» больше не равно «Всего».** В «Всего» входит и экспортёр, чей цикл
  вышел по ошибке конфигурации: он не читает и ничего не ждёт. Подробнее —
  [API.md](API.md#get-apistatus).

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

## Откат курсора Elasticsearch / OpenSearch

**Контекст.** С 2.9 документ курсора пишется условно: `version_type=external`, `version` = `Id`
позиции. Кластер отвергает (409) запись, у которой `Id` не больше текущей версии документа —
так более старая запись, брошенная персистером по `saveTimeout` и доехавшая с опозданием,
не может откатить курсор назад. Отвергнутая запись не считается ошибкой: в логе только DEBUG
`rejected a stale cursor write at id N`, метрика `onec_log_cursor_failures_total` не растёт.

Всё остальное — ошибка. Недоступный узел, 5xx, индекс курсора, заблокированный на запись по
flood-stage watermark (`index.blocks.read_only_allow_delete`), отказ прав — с 2.9 такая запись
инкрементирует `onec_log_cursor_failures_total`, watermark удерживается и повторяется, и в логе
появляется WARN `Failed to persist cursor watermark at id N for <destination> (will retry)`
(с ограничением частоты). До 2.9 у Elasticsearch и OpenSearch эти исходы отдавались как успех:
счётчик не рос никогда, повтора не было, и на рестарте журнал перечитывался от более старой
позиции. Отличать одно от другого просто: 409 виден только в DEBUG и счётчик стоит; всё прочее
даёт WARN и растущий счётчик.

**Следствие для ручного отката.** Правка документа курсора «на месте» (перезапись через
`_doc`/`_update`) поднимает `_version` на единицу выше последнего `Id`, поэтому ближайшее
сохранение экспортёра может быть отвергнуто — дальше `Id` обгоняет версию и запись проходит.
Чтобы откатить курсор без этого окна:

```bash
# 1. Остановите экспортёр.
# 2. Удалите документ курсора и дождитесь истечения tombstone (index.gc_deletes, по умолчанию 1m),
#    либо сразу удалите индекс курсора целиком — тогда версии сбрасываются немедленно.
curl -XDELETE "$ES/.event-log-cursors/_doc/<index>__<qualifier>"
# 3. Запустите экспортёр: он не найдёт курсор и перечитает журнал с начала (дубликаты, не потери).
```

**Симптом застрявшего курсора.** Одиночный отказ — норма (тот самый страгглер), он остаётся в
DEBUG. Серия отказов подряд, без единой принятой записи между ними, эскалируется до WARN:

```
ElasticSearch has refused 20 cursor writes in a row, latest at id 137: the stored cursor document
is newer than the positions this exporter produces, so the cursor is not advancing — ...
```

Значит, `_version` документа стоит выше `Id`, которые выдаёт экспортёр, и курсор не двигается
вообще. Причины: экспортёры делят один документ курсора без собственного `storageQualifier`
(конфигурация, при которой они и без того затирают курсоры друг друга — раздайте квалификаторы),
либо прогон стартовал «с нуля» при живом документе курсора (`loadArchive=true` или ручной откат).

До 2.9 к этому же приводил сбой **чтения** курсора на старте: ошибка глоталась и выглядела как
«курсора нет», экспортёр перечитывал журнал с начала, а его `Id` начинались с единицы и проигрывали
версии документа до конца прогона. Теперь такой сбой роняет старт — см. соседний раздел
«Апгрейд 2.8 → 2.9: недоступный ES/OpenSearch на старте роняет экспортёр».

---

## Метрика lost: безвозвратная потеря, не дубликаты

**Симптом:** горит [OnecLogEventsLost](#oneclogeventslost) — вырос `onec_log_events_lost_total`.

**Что означает.** В отличие от `spilled` (события сохранены на диск и будут проиграны
повторно) и от ситуации со старым курсором (после рестарта возможны дубликаты, но не
потери), метрика `lost` — это **безвозвратная потеря событий**. Так помечаются батчи,
которые не удалось ни записать в primary storage, ни сохранить в spill-буфер, и за которые
ушёл курсор — см. «Когда растёт» ниже:

- терминальный сбой записи при недоступном/переполненном spill-буфере
  (`OnecLogSpillBufferFull`). Ошибка диска пишется строкой `Failed to spill N items to disk: …`
  со стектрейсом причины. До 2.9 той же строкой с `ClosedByInterruptException` в стектрейсе выглядела
  остановка экспортёра во время сбоя хранилища: форсированная остановка прерывала поток записи, и
  спилл на нём падал; у ClickHouse то же давала остановка исполнителя хранилища. С 2.9 запись в буфер
  идёт на собственном потоке буфера и прерыванию не подвержена (#124, #113);
- `Error` на записи в хранилище — только **без сохраняемого курсора** (стороннее хранилище через
  `exportStorageFactory`). Spill `Error` не принимает (строка `Write failed with an Error, N items not
  spilled`), но с 2.9 это и не потеря: сессия отказывает на `Error`, батч остаётся перед курсором, и
  следующая сессия его перечитывает — `discarded{reason="in_flight"}`, а экспортёр в отказе с причиной
  `Error` (ADR-0013, раздел [«Отказ с причиной `Error`»](#отказ-с-причиной-error)). Любое другое исключение
  хранилища с 2.9 уводит батч в spill (ADR-0007); до 2.9 так терял батчи ClickHouse — см.
  «Апгрейд 2.8 → 2.9: ClickHouse при сбое записи спиллит батч, а не теряет». С #129 `Error`
  асинхронной отправки HTTP-хранилищ и ES/OS тоже проходит насквозь без повторов и спилла; обычным
  сбоем остаётся только `Error`, завёрнутый сторонним хранилищем в своё исключение;
- сбой хранилища при **выключенном** спилле (`onec.log.spill.enabled=false`; у менеджера без стартера
  спилла нет вовсе): батч теряется, когда кончились попытки записи хранилища и повторы экспортёра
  (`onec.log.exporter.retry-attempts`). С 2.9 (#122) подключение больше не идёт циклом, и с умолчаниями
  потеря наступает через ~12–24 с недоступности, а не через ~6 мин (оценка по формулам, ADR-0010);
- события, отброшенные на shutdown, и батчи, брошенные на нём в полёте, когда курсор **не**
  персистится (writer не реализует `EventLogPositionWriter`) — перечитать их будет нечем.

**Не потеря: запись в уже закрытый spill-буфер.** Отказ хранилища пришёл после того, как экспортёр
закрыл spill; строка `Spill buffer already closed — N items not spilled (storage failure: ...)`.
Бывает только на остановке, и при сохраняемом курсоре курсор за такой батч не уходит: следующая
сессия его перечитает. Учитывается он в `onec_log_events_discarded_total` — с `reason="in_flight"`,
если экспортёр бросил батч на дедлайне, и с `reason="cursor_held"`, если дождался отказа уже после
закрытия курсора (ниже). Потеря — только без сохраняемого курсора. До 2.9 строка заканчивалась на
`N items lost`, и батч считался в `lost` (#126); до 2.8.x ситуация не учитывалась вовсе и в логе
выглядела иначе — по двум WARN из retry-слоя
`Operation failed (attempt N/3), retrying in ...ms: DiskSpillWriter is already closed`, без числа
событий; при разборе инцидента на старой версии искать надо именно их.

С 2.8.x это **не типичный** исход forced-shutdown: `close()` держит буфер открытым, пока записи в
полёте не завершатся (`onec.log.spill.close-drain-timeout-ms`), и брошенный на дедлайне батч обычно
успевает лечь на диск. Ситуация осталась для двух случаев — бюджет дренажа истёк (см.
`onec_log_spill_drain_timeout_total` ниже) либо запись стартовала уже после дренажа.

**Когда растёт.** Не тогда, когда батч не приняли хранилище и спилл, а когда курсор уходит за него —
экспортёр отдаёт на сохранение курсор на этом батче или дальше (с 2.9, #126, ADR-0012). Пока курсор
держит более ранний батч, остановка сессии возвращает события на перечитку, и потери нет.

- В обычной работе разницы не видно: курсор уходит за батч вместе с соседними.
- Если курсор держит спилл — буфер переполнился посреди сбоя, — потерянные за ним батчи засчитываются,
  когда replay или вытеснение пропустят курсор, иногда через часы после сбоя. В момент сбоя громко
  говорит [`OnecLogSpillBufferFull`](#oneclogspillbufferfull).
- Если сессия останавливается раньше, такие батчи учитываются в
  `onec_log_events_discarded_total{reason="cursor_held"}`: курсор стоит перед ними, и следующая сессия
  перечитает их. Туда же — батч, отказ по которому пришёл, когда курсор уже закрыт: поток записи пережил
  форсированный бюджет остановки, как бывает у Logstash и HTTP-хранилищ.
- Без сохраняемого курсора перечитывать нечем, и `lost` растёт сразу.

Не учитывается ни так, ни так: неудачное финальное сохранение курсора на остановке и крах процесса.
Сохранённый курсор тогда отстаёт от уже засчитанного, и часть засчитанных в `lost` батчей
перечитается — дубликаты, а не потеря.

**Кто её инкрементирует.** Одно место — `EventLogExporter`: только он знает, уходит ли курсор за
батч. Декоратор спилла отдаёт ему не взятый ни хранилищем, ни буфером батч терминальным отказом
записи и сам ничего не считает (с 2.9, #126); до этого его потери шли в ряд
`onec_log_events_lost_total{destination}` без метки `exporter`. Хранилища исход не учитывают —
любое исключение, которое они бросают, уводит батч в spill, и он будет доставлен. До версии 2.7.1 `LogstashStorage` и HTTP-база
(Loki/Alloy/VictoriaLogs) считали потерю сами: при включённом spill это давало **ложный**
`lost` ровно в том сценарии, ради которого spill и существует, а при выключенном — кратный
учёт (по одному инкременту на каждую внешнюю retry-попытку). После обновления значение
счётчика **снижается**; пороги алертов, откалиброванные на завышенных числах, стоит
пересмотреть.

**Единица учёта** — батч экспортёра, а не под-батч хранилища. `LogstashStorage` шлёт
под-батчи по индексам последовательно, поэтому при сбое на третьем первые два уже
доставлены, а экспортёр заспиллит и переотправит весь батч. Дубликаты штатны
(at-least-once).

**Отдельно: `onec_log_events_discarded_total`.** Недоставленные события, за которые курсор к концу
сессии не ушёл, попадают сюда, а не в `lost`: при живом курсоре они будут перечитаны после
рестарта. Тег `reason`:

| `reason` | Что это |
| :--- | :--- |
| `shutdown` | остаток очереди на остановке |
| `queue_full_on_cancel` | продюсер не смог положить событие в полную очередь при отмене |
| `in_flight` | брошенный батч (с 2.9): исход его записи неизвестен, а сессия кончилась — на остановке, пока запись была в полёте, или на сломанной записи, на которой сессия отказала: `Error`, сообщённый записью, сбой мимо слоя повторов, прерывание потока записи вне остановки (ADR-0013). Исход записи неизвестен: если она прошла или декоратор успел заспиллить батч, перечитка даст дубликаты |
| `cursor_held` | батч, который не приняли ни хранилище, ни буфер, но курсор к концу сессии до него не дошёл (с 2.9). Ищите, почему спилл не держал данные: `OnecLogSpillBufferFull`, ошибки диска. Если в журнале `Spill buffer already closed`, запись не уложилась в дренаж буфера — см. `onec_log_spill_drain_timeout_total` ниже: там же, когда поднимать `close-drain-timeout-ms`, а когда `onec.log.shutdown.*`. Без спилла это отказ хранилища, пришедший после закрытия курсора (Logstash и HTTP-хранилища держат поток записи до своих таймаутов): события перечитаются, разбирать надо сбой хранилища |

Без сохраняемого курсора те же события — `lost`.

> `discarded` — **не** гарантия доставки. Если 1С успела ротировать `.lgp` до рестарта,
> reader откатится на новую позицию и эти события всё-таки потеряются.

**Брошенный на дедлайне батч.** Батч, запись которого не уложилась в `shutdown.force-timeout-sec`,
экспортёр бросает: отменять запись нельзя — `CompletableFuture.cancel` не прерывает выполняющуюся
задачу. Курсор за него не уходит, и при сохраняемом курсоре он учитывается в
`discarded{reason="in_flight"}`, со спиллом и без (с 2.9; до неё без спилла курсор уходил за батч, и
тот был `lost`). Без сохраняемого курсора это `lost` — и может оказаться завышением: запись могла
пройти уже после дедлайна, а декоратор — успеть заспиллить батч. Завышение здесь безопаснее: оно даёт
алерт, а не тишину. До 2.9 тот же батч, если его запись падала на закрытом буфере спилла, декоратор
считал в `lost` и при сохраняемом курсоре (#126).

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
> этот счётчик с `events_lost` (события) бессмысленно. Что стало с этими батчами, показывает
> `discarded` (`in_flight`, `cursor_held`) в том же окне, а без сохраняемого курсора — `lost`;
> число незавершённых записей — WARN
> `Closing the spill buffer for <destination> with N write(s) still in flight after Mms`.

Ненулевое значение — сигнал, что бюджет мал для этого бэкенда: поднять
`onec.log.spill.close-drain-timeout-ms`. Но если в WARN есть пометка `(cut short by the Nms close budget)`
или это строка `Skipping ...`, поднимать надо не его, а `onec.log.shutdown.*`: дренаж тратит **общий**
бюджет остановки, а не свой, и его съел кто-то раньше по цепочке — обычно `SpillReplayService.close()`.

До 2.9 у Loki/Alloy/VictoriaLogs и ES/OS счётчик давала и запись, которую закрытие застало в паузе перед
повтором отправки. Бюджет тут ни при чём: такая запись не завершалась вовсе, её поток висел до конца
процесса, и поднятие `close-drain-timeout-ms` не помогало. С 2.9 закрытие обрывает паузу, запись сразу
кончается ошибкой закрытия, и батч успевает в спилл.

**Почему перезапуск их НЕ перечитает.** Экспортер версионирует курсор по gap-free
watermark: подтверждение батча (успех, spill или потеря) продвигает watermark по
непрерывному префиксу. Это осознанный размен — при терминальном сбое watermark
проходит **над** потерянным батчем, чтобы курсор оставался непрерывным (иначе он
застрял бы навсегда). Следствие: потерянные события не остаются «позади» курсора и
после рестарта не перечитываются.

Исключение — батч, брошенный на дедлайне forced-shutdown (до 2.9 — только при включённом
spill): его судьба на тот момент неизвестна, поэтому watermark **не** подтверждается и курсор
останавливается перед ним. В логе это видно как `Cursor watermark for <destination> stopped at <position>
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
   а не в `lost`. Если спилл выключен намеренно, поднять терпение записи до потери:
   `maximum-retries` и `max-retry-timeout-sec` хранилища (`onec.log.<хранилище>.*`) и
   `onec.log.exporter.retry-attempts` (ADR-0010).
3. Post-mortem: объём потерь = значение счётчика; восстановление из исходных `.lgp`
   возможно только ручным реэкспортом с более ранней позиции.

---

## Апгрейд 2.8 → 2.9: bulk-ответы ES/OS с ошибками больше не считаются успехом

**Кого касается:** всех, кто пишет в Elasticsearch или OpenSearch. Это единственное изменение 2.9 с
реальным риском апгрейда — прочитать до обновления, а не после первого алерта.

**Что было.** Если бэкенд отвечал `errors: true`, но список `items` приходил пустым, усечённым или
без объектов ошибок, экспортёр не мог сопоставить отказ с документами, логировал на DEBUG
`all succeeded after partial retry` и **отчитывался успехом**. Курсор продвигался за данные, которые
бэкенд отверг, spill не срабатывал. Потеря была тихой: ни ошибки, ни метрики.

**Что стало.** Всё, что ответ не пометил успешным явно, считается отказавшим. Такой батч
отказывает, `FallbackEventLogWriter` кладёт его на диск и курсор удерживается до replay.

**Что вы увидите после апгрейда.** На инсталляциях, где бэкенд или прокси перед ним отвечает таким
образом, появится ненулевой `onec_log_events_bulk_unattributed_total`, вырастет объём spill-буфера и
**появятся дубли при replay**. Это работающая гарантия, а не регресс: раньше те же события просто
исчезали.

**Что сделать до апгрейда.**

1. **Включить `deterministicIds`** — именно до, а не после. Дедупликация работает только для
   документов, записанных уже с флагом: события, ушедшие в индекс с авто-`_id`, и батчи, спилленные
   до включения, при replay не схлопнутся. Идентификатор строится как `fileName_endPosition` с
   префиксом `storageQualifier`, коллизий между разными событиями нет. См. соседнюю заметку про
   смену формата `_id` при появлении квалификатора.
2. **Заложить объём под spill.** Оценивать нужно по всему батчу экспортёра, а не по упавшему
   под-батчу: при `separation=D` один вызов записи даёт несколько индекс-батчей, но отказ на любом из
   них проваливает вызов целиком, и на диск уходит исходный список. Отказ на третьем из пяти индексов
   означает replay всех пяти.
3. **Добавить на дашборд `onec_log_events_bulk_unattributed_total`.** Устойчиво ненулевое значение —
   это неисправный прокси или бэкенд, а не свойство нагрузки.

**Откат.** Отдельного флага нет: прежнее поведение теряло данные молча. Если рост spill неприемлем,
чинить надо причину — посредника, который портит bulk-ответ.

---

## Апгрейд 2.8 → 2.9: ClickHouse при сбое записи спиллит батч, а не теряет

**Кого касается:** всех, кто пишет в ClickHouse с включённым spill (`onec.log.spill.enabled=true` —
значение по умолчанию).

**Что было.** Недоступный ClickHouse отвечает на запись сырым `SQLException` (таймаут пула Hikari,
сбой `executeBatch`), а spill принимал только закрытый список типов исключений. Батч считался
потерянным, курсор уходил за него: в логе `ERROR Write failed with non-retriable error, N items lost`,
растёт `onec_log_events_lost_total` — по батчу на каждую запись, пока не откроется circuit breaker (по
умолчанию пять). Так же терялись батчи при ошибке схемы (DDL) и при насыщении пула на здоровом
ClickHouse.

**Что стало.** Любой сбой записи уводит батч в spill-буфер, курсор держится до replay. Сбой хранилища
из причин `lost` ушёл: остались сбой самого буфера (полон, ошибка диска) и эвикция непроигранного
файла — и то лишь когда курсор уходит за батч; на остановке при сохраняемом курсоре это не потеря, а
перечитка (раздел «Метрика lost», ADR-0007, ADR-0012). `Error` при сохраняемом курсоре тоже не потеря:
сессия на нём отказывает, батч перечитывается (ADR-0013).

**Что вы увидите после апгрейда.**

- При сбое ClickHouse растёт `onec_log_events_spilled_total`, а не `onec_log_events_lost_total`. В логе —
  `WARN Spilled N items to disk due to storage failure: …`; если ClickHouse отверг сам INSERT, в
  сообщении есть текст драйвера, SQLState и код ClickHouse:
  `…: Code: 60. DB::Exception: … (SQLState=22000, ErrorCode=60)`.
- **Возможны дубли при replay.** `EventLogItems` — таблица `MergeTree`, повторы она не схлопывает.
  Батч, который ClickHouse успел записать, но подтверждение не дошло (например, таймаут чтения),
  раньше считался потерянным и лежал в таблице один раз; теперь он проигрывается повторно. Это
  at-least-once по контракту.
- **Батч, который ClickHouse не примет никогда, держит курсор,** пока replay не отправит его в
  карантин: хранилище должно отвергнуть его `quarantine-after-failures` раз (3 по умолчанию), каждый
  раз принимая при этом другие события — см. [OnecLogSpillQuarantined](#oneclogspillquarantined).
  Ошибка схемы или доступа к таким не относится — пока она держится, ClickHouse не принимает ничего,
  неудачи не засчитываются; её чинит оператор, и после этого replay доставляет. Сколько файлов ждёт
  replay, показывает `onec_log_spill_pending_files`.

**Что сделать.** Ничего обязательного. Если вы сверяли `onec_log_events_lost_total` с простоями
ClickHouse, сверяйте теперь `onec_log_events_spilled_total` и `onec_log_spill_pending_files`. При
разборе инцидента на старой версии рост `lost` при недоступном ClickHouse — это и есть исправленный
дефект, а не сбой буфера.

---

## Апгрейд 2.8 → 2.9: `onec_log_events_rejected_total` — потери вне `events_lost`

**Кого касается:** тех, кто пишет в Alloy (OTLP).

Ответ `200` больше не означает, что коллектор сохранил всё: разбирается `partial_success`, и явно
отклонённые записи попадают в `onec_log_events_rejected_total`. Раньше они были невидимы полностью.

Батч при этом **завершается успешно и не уходит в spill**. Это осознанный компромисс: OTLP не
сообщает, какие именно записи отклонены, поэтому не принять батч значило бы повторно доставить уже
принятые записи, а поскольку коллектор отклоняет записи по их данным (кривая отметка времени, слишком
большой атрибут), replay он отклонял бы так же — вечный цикл, который никогда не сойдётся.

**Что это значит для мониторинга:** на OTLP-назначении зелёный `onec_log_events_lost_total` **не**
означает «потерь нет». На дашборде обе метрики рядом — панели Events Lost и Events Rejected, — а на
рост `onec_log_events_rejected_total` горит [OnecLogEventsRejected](#oneclogeventsrejected) (#131).

---

## Апгрейд 2.8 → 2.9: порог переполнения spill-буфера учитывает записи в полёте

**Кого касается:** только тех, у кого `onec.log.spill.max-size-mb` выставлен небольшим **и**
`onec.log.exporter.writing-max-dop` больше 1. На значениях по умолчанию (буфер 1 ГБ, `portion` 1000,
`dop` 1) разницы нет.

Сериализация spill-батча теперь идёт вне общего замка, поэтому проверка вместимости учитывает не
только файлы на диске, но и байты, зарезервированные записями, которые прямо сейчас сериализуются.
Без этого параллельные писатели проходили бы одну и ту же проверку и переполняли буфер на N батчей
вместо одного.

Практическое следствие: отказ «буфер полон» наступает чуть раньше, примерно на
`writing-max-dop × portion × 1 КБ` оценочных байт. При `dop = 4` и `portion = 1000` это ~4 МБ — шум
для гигабайтного буфера и заметно для буфера в десятки мегабайт. Если `max-size-mb` у вас маленький,
проверьте запас.

---

## Апгрейд 2.8 → 2.9: `responseTimeout` начал работать

**Кого касается:** тех, у кого в конфигурации Loki, Alloy или VictoriaLogs задан `responseTimeout`,
и тех, кто собирает эти узлы кодом.

До 2.9 поле не читала ни одна строчка: фактическим дедлайном запроса был `batchTimeout`. Теперь
дедлайн — `responseTimeout`, если он задан, иначе `batchTimeout`. У `java.net.http` дедлайн один,
поэтому оба сразу применить нельзя.

**Дефолт поля изменён с `30s` на «не задан».** Это и делает апгрейд безопасным: с не-null дефолтом
«не трогали» неотличимо от «поставили 30s», и любой, кто поднял `batchTimeout` до 120 с, молча
получил бы обрыв на 30-й секунде. На дефолтных настройках не меняется ничего.

**Что проверить:** если `responseTimeout` был задан осознанно — он теперь действительно применяется,
и значение стоит перепроверить. Неположительное значение (`0s`) больше не принимается: отвергается
при создании хранилища.

⚠️ **Бинарно-несовместимое изменение публичного API.** Удалены константы
`LokiNode.DEFAULT_RESPONSE_TIMEOUT`, `AlloyNode.DEFAULT_RESPONSE_TIMEOUT` и
`VictoriaLogsNode.DEFAULT_RESPONSE_TIMEOUT` — после перехода на null-дефолт они перестали быть
дефолтом, а публичная константа с таким именем провоцирует восстановить инициализатор. Внутри
репозитория ссылок на них не было, но код, собранный против 2.8 и ссылающийся на них, получит
`NoSuchFieldError`. Пересоберите такой код против 2.9.

Узлы дополнительно реализуют новый интерфейс `ResponseTimeoutConfigurable` — это добавление, оно
ничего не ломает.

⚠️ **А вот в существующий `BearerAuthConfigurable` добавлен метод `getBearerToken()` — это ломает
внешние реализации.** Внутри репозитория интерфейс реализуют только три узла, и у них геттер уже был
от Lombok, но сторонний класс, реализующий `BearerAuthConfigurable`, перестанет компилироваться, пока
метод не добавят. Метод нужен, чтобы `checkSettings` мог отвергнуть `BEARER` без токена, не зная
конкретного типа узла.

---

## Апгрейд 2.8 → 2.9: `API_KEY` у Loki/Alloy/VictoriaLogs теперь отказ на старте

**Кого касается:** тех, у кого в конфигурации Loki, Alloy или VictoriaLogs указан
`authenticationType: API_KEY`.

Эти бэкенды API-ключей не поддерживают вовсе. Раньше конфигурация принималась, заголовок авторизации
не ставился, запрос уходил и получал `401`, а в лог на **каждый POST** писался WARN
`Unsupported authentication type API_KEY`. То есть конфигурация была ошибочной, но выглядела рабочей.

Теперь такая нода отвергается при создании хранилища: `IllegalArgumentException` с указанием, что
использовать вместо (`NONE`, `BASIC` или `BEARER`). Проверка стоит в
`AbstractHttpStorage.checkSettings`, поэтому одинаково срабатывает для Spring-бинов, `storages.json`
из UI и тестов.

**CLI ведёт себя иначе, и это сознательно.** `StorageWriterFactory` понижает неподдерживаемую схему до
`NONE` с одним предупреждением ещё до создания узла, то есть до проверки дело не доходит: разовая
команда снисходительна там, где долгоживущий экспортёр должен отказать. Сигнал оператор всё равно
получает — один раз, а не на каждый запрос.

Заодно: **`BEARER` без токена теперь тоже отказ на старте**, по той же причине — заголовок не
ставился, бэкенд отвечал 401 на каждый батч, и единственным сигналом был per-request WARN. И
**неположительный `responseTimeout`** (например `0s` как попытка «отключить таймаут») отвергается там
же: `HttpRequest.Builder.timeout` бросает на такой длительности внутри пути отправки, то есть давал бы
отказ на каждом батче.

Пустым токен считается по `isBlank`, а не `isEmpty`: строка из пробелов ушла бы как
`Authorization: Bearer   ` — тот же 401 на каждый батч и так же без сигнала.

**Что делать:** до апгрейда проверить конфигурации — `authenticationType` у loki/alloy/victorialogs.
Если там `API_KEY`, авторизация и так не работала: заменить на `BEARER` (и задать `bearerToken`) или
на `BASIC`.

⚠️ **В `onec-log-server` это не fail-fast.** `ExporterRevivalScheduler` перезапускает упавшие
экспортёры раз в минуту (`onec.log.server.exporter-revival-interval-ms`, по умолчанию 60 000 мс) и
глушит исключения, поэтому ошибочный конфиг даст не одну ошибку при старте, а ошибку раз в минуту
бесконечно. По шуму это всё равно лучше WARN на каждый POST, но искать причину надо в логах — в
`/api/status` она пока не выводится.

---

## Апгрейд 2.8 → 2.9: выведенный `spring.lifecycle.timeout-per-shutdown-phase`

**Кого касается:** всех, кто держит `onec-log-spring-boot-starter` на classpath — включая
приложения, встраивающие стартер в свой Spring-контекст, а не только `onec-log-server`.

`spring.lifecycle.timeout-per-shutdown-phase` теперь **выводится**, если не задан явно:
`onec.log.shutdown.graceful-timeout-sec + force-timeout-sec + 5 с`, то есть 40 с при значениях по
умолчанию вместо спринговых 30 с.

**Что меняется на практике.** Свойство лимитирует фазу остановки целиком, а не только бины
экспортёра: у приложения с другими `SmartLifecycle`-бинами в той же фазе окно их остановки
удлиняется с 30 до 40 с. Заметно это только тогда, когда какой-то бин действительно упирается в
лимит — штатная остановка как была, так и остаётся мгновенной.

**Зачем.** Дефолт Spring короче бюджета `ExportersManager.stop()` (35 с), и на этой границе
дренаж очереди обрывался: `Shutdown phase ... ends with 1 bean still running after timeout of
...ms`, контекст закрывается на
недописанных батчах, курсор не продвинут. Прибитая константа проблему не решала — она разошлась бы
с бюджетом у любого, кто поднял `graceful-timeout-sec`, а это документированный совет при
включённом spill.

**Как вернуть прежнее поведение.** Задать свойство явно — выведенное значение не перекрывает
заданное оператором никогда:

```properties
spring.lifecycle.timeout-per-shutdown-phase=30s
```

Следить за тем, чтобы явное значение перекрывало бюджет остановки, придётся самостоятельно.
Вывод отключается и вместе с экспортёрами — при `onec.log.enabled=false` post-processor не
вмешивается вовсе.

---

## Апгрейд 2.8 → 2.9: недоступный ES/OpenSearch на старте роняет экспортёр

**Кого касается:** экспортёров в Elasticsearch и OpenSearch. ClickHouse так вёл себя всегда.

**Что изменилось.** Ошибка чтения курсора на старте (недоступный узел, таймаут, 5xx, проблема с
маппингом) больше не превращается в «курсора нет». `EventLogExporter` падает с
`ExportConnectionException: Failed to read event log position`, вместо того чтобы записать
`No previous position found. Starting from beginning.` и перечитать журнал целиком.

Отсутствие курсора по-прежнему даёт штатный старт с начала: документа нет (`found=false`) или
индекс курсора ещё не создан — кластер отвечает 404 с `index_not_found_exception`, так выглядит
первый запуск нового экспортёра.

Начиная с этой же версии проверяется **тип** ошибки, а не только статус: 404, пришедший не от
кластера, а спереди него (обратный прокси, API-шлюз, неверный префикс пути или базовый URL),
роняет старт, как любая другая ошибка чтения. Оба клиента подставляют в такой ответ собственный
тип (`http_status_404` у Elasticsearch, `string_error` у OpenSearch), а 404 с неразбираемым телом
вообще не доходит до классификации — он приходит транспортной ошибкой без статуса. Симптом
конфигурационной ошибки поэтому больше не выглядит как первый запуск: если после смены адреса
узла или маршрута экспортёр падает на чтении курсора — проверяйте, что базовый URL узла указывает
на сам кластер, а не на маршрут перед ним.

**Почему так лучше.** Перечитывание журнала с нуля — это не только дубликаты. С условной записью
курсора (`version_type=external`, см. «Откат курсора Elasticsearch / OpenSearch») позиции после
фальстарта начинаются с `Id=1`, а `_version` документа стоит на последней сохранённой позиции,
поэтому **все** записи курсора отвергаются 409 до тех пор, пока `Id` снова не обгонит `_version`.
Если журнал успел ротироваться, курсор не сдвинется до конца прогона.

**Что нужно оператору.**

- **`onec-log-cli` не затронут** — у него нет чтения курсора вовсе, экспорт всегда идёт от заданной
  позиции.
- Везде, где экспортёры ведёт `ExportersManager` (стартер и сервер), упавшая сессия даёт ERROR
  `Failed to execute EventLogExporter for database: <ИБ>`, инкремент
  `onec_log_manager_exporters_errors_total` и повтор после паузы, которая удваивается от
  `onec.log.exporter.restart-delay-sec` (по умолчанию 5 с) до `max-restart-delay-sec` (300 с);
  повтор той же причины пишется одной строкой WARN. Пока бэкенд лежит, это будет повторяться в
  цикле — растущий счётчик ошибок на фоне недоступного ES/OpenSearch теперь ожидаемая картина, а не
  признак порчи данных.
- Если экспортёр не поднимается после апгрейда, проверяйте доступность узлов и права на индекс
  курсора, а не конфигурацию журнала: раньше та же ошибка проходила молча и выглядела как
  «первый запуск».

---

## Апгрейд 2.8 → 2.9: каталог spill изолирован по экспортёру

Каталог spill-буфера стал `<base>/<destination>/<db>-<storageQualifier>` вместо
`<base>/<destination>/<db>`. Раскладка, сентинел для вызовов без квалификатора и правила
одноразового усыновления легаси-каталога описаны в
[`docs/design/spill-rpo.md`](design/spill-rpo.md). Что нужно сделать оператору:

1. **Остановите старый экземпляр до запуска нового** на том же `onec.log.spill.directory`.
   Ownership-маркеров в спилле нет: старый процесс, продолжающий писать в легаси-каталог, пока новый
   его вычерпывает, увидит исчезновение своих файлов как эвикцию и начислит ложный
   `onec_log_events_lost_total` с продвижением курсора. Обычный последовательный рестарт этого
   сценария не создаёт.

2. **Пересчитайте объём тома.** `max-size-mb` ограничивает **один** буфер, а буферов теперь по числу
   экспортёров: планируйте `N × max-size-mb`. Раньше все экспортёры одной пары `(бэкенд, ИБ)` делили
   каталог, и суммарный объём держался около одного потолка сам собой.

3. **Поправьте дашборды и алерты.** `onec_log_spill_pending_files` и `onec_log_spill_pending_bytes`
   получили теги `exporter` и `qualifier`. Правила и дашборд из `dev/` обновлены в этом же релизе;
   свои — проверьте на инвариант «join gauge со счётчиком требует явного `on(...)`»
   ([CONFIGURATION.md](CONFIGURATION.md)): голый бинарный оператор молча перестанет находить пары.

4. **`usagePercent` в `/actuator/health` сменил смысл** — это заполненность самого полного буфера, а
   не сумма по всему дереву. Прежняя формула делила сумму на потолок одного writer'а, поэтому после
   разделения каталогов отдавала бы `DOWN` при полностью здоровых буферах, а вместе с
   `HEALTHCHECK` в `Dockerfile` — рестарт контейнера ровно во время аварии бэкенда. Агрегат остался
   в деталях как `sizeBytes`, число буферов — как `bufferCount`; порога на агрегат нет, так что
   свободное место на томе отслеживайте отдельно.

5. **Сразу после апгрейда возможен всплеск эвикции.** Если усыновлённые из общего каталога байты
   превышают `max-size-mb` одного экспортёра, первый же cleanup вытеснит самые старые файлы. Это
   ожидаемо, а не регрессия: раньше тот же объём просто делился между несколькими writer'ами.

---

## Апгрейд 2.8 → 2.9: метрики circuit breaker хранилища — по экспортёру

**Кого касается:** тех, у кого дашборды, алерты или правила записи читают `onec_log_circuit_breaker_*` circuit breaker
хранилища, и тех, кто скопировал к себе правило `OnecLogCircuitBreakerMeterLeak`. Серий circuit breaker сервисов
запросов это не касается.

Метры `onec_log_circuit_breaker_*` circuit breaker хранилища получили метки `destination`, `exporter` и
`qualifier`, те же, что у гейджей спилла (#115, ADR-0011). Раньше у них была одна метка `name` — тип бэкенда,
например `loki-storage`, — и все хранилища одного типа делили серии: гейдж состояния показывал первое созданное
хранилище, а остановка любого экспортёра снимала серии у всех до создания следующего. Что нужно сделать оператору:

1. **Поправьте свои дашборды и алерты.** Селектор `{name="loki-storage"}` по-прежнему матчится, но возвращает серию
   на экспортёр, а не одну. Выражение без агрегации даёт N рядов, а бинарный оператор с другим набором меток без
   `on(...)` перестанет находить пары. Серии circuit breaker сервисов запросов (`clickhouse-query`,
   `elasticsearch-query`, `opensearch-query`) не изменились, у них по-прежнему одна метка `name`. Отличить их от
   серий хранилищ можно по `exporter!=""`. Дашборд и правила из `dev/` обновлены в этом же релизе.
2. **Гейдж состояния бывает `NaN`.** Серии экспортёра живут до его остановки. Между сессиями — в паузе перед
   повторной попыткой после отказа сессии — circuit breaker'а нет, и гейдж отдаёт `NaN`. Счётчики `calls`,
   `failures` и `state_transitions` при перезапуске сессии не обнуляются.
3. **Алерт `OnecLogCircuitBreakerMeterLeak` удалён.** Утечку метров внутри процесса он поймать не мог: Micrometer
   не отдаёт двух серий с одинаковыми метками. А `count by(name)` срабатывал на любой установке из двух и более
   экземпляров. Если правило скопировано в ваш Prometheus, удалите его: с метками экспортёра оно горит на штатной
   конфигурации. Вместо него — [OnecLogCircuitBreakerRejecting](#oneclogcircuitbreakerrejecting).
4. **Экспортёры сверх `max-tracked-exporters`** получают `exporter="_overflow"` со своим `qualifier`, как в
   гейджах спилла: серии у них не общие, но и не снимаются при остановке — до рестарта процесса.

---

## Апгрейд 2.8 → 2.9: `events_lost` растёт, когда курсор уходит за батч

**Кого касается:** тех, у кого дашборды, алерты или SLO читают `onec_log_events_lost_total` или
`onec_log_events_discarded_total`, и тех, кто ищет потери в журнале по строкам `items lost`.

`lost` раньше рос в момент, когда батч не приняли ни хранилище, ни буфер спилла. Но потерянным батч
становится, только когда курсор уходит за него, — до этого остановка возвращает его события на
перечитку. Теперь счётчик растёт именно тогда (#126, ADR-0012). Что изменилось:

1. **Меньше `lost` на остановке.** Батч, брошенный на дедлайне остановки, и батч, отказ по которому
   пришёл на закрытом буфере спилла, при сохраняемом курсоре больше не `lost`, а
   `discarded{reason="in_flight"}` или `discarded{reason="cursor_held"}`: следующая сессия перечитывает их.
   Без спилла брошенный батч раньше отпускал курсор и был `lost`, теперь держит курсор и перечитывается.
2. **`lost` позже при переполненном буфере.** Батчи, которые не взял переполненный буфер, засчитываются,
   когда replay или вытеснение пропустят курсор через заспилленные батчи перед ними. Во время сбоя о
   переполнении говорит `OnecLogSpillBufferFull`; рестарт до replay переводит такие батчи в
   `discarded{reason="cursor_held"}`.
3. **У `onec_log_events_discarded_total` два новых значения `reason`** — `in_flight` и `cursor_held`. Ряды
   заводятся вместе с экспортёром, нулевые. Алерты и панели по `discarded` без фильтра по `reason` увидят
   больше событий: туда теперь идут и бывшие `lost` с остановок.
4. **Исчез ряд `onec_log_events_lost_total{destination}` без метки `exporter`.** Его вёл декоратор спилла;
   теперь все потери считает экспортёр, с меткой `exporter`. `sum by (exporter)` больше не даёт строки с
   пустым `exporter`, а запрос с `exporter="…"` видит и бывшие потери декоратора.
5. **Строки журнала.** Строка пишется, когда батч не взяли, а потерю решает курсор позже, поэтому
   строки об отказе больше не говорят `lost`: искать по `items lost` бесполезно, итог — в
   `onec_log_events_lost_total` и `onec_log_events_discarded_total`. Алерты и фильтры журнала по
   `items lost` замолчат — переведите их на эти метрики. Было → стало:
   - `Spill buffer already closed — N items lost` → `… N items not spilled`;
   - `Write failed with an Error, N items lost without spilling` → `… N items not spilled`;
   - `Failed to spill N items to disk, data lost: …` → `Failed to spill N items to disk: …`;
   - `Unexpected spill failure, N items lost` → `… N items not spilled`;
   - у экспортёра `Failed to write batch after N attempt(s), M items lost to <dst>`,
     `Circuit breaker rejected the batch for <dst>, N items lost: …` и
     `Unexpected write failure during drain, N items lost for <dst>` — `items not delivered` вместо
     `items lost`;
   - у экспортёра `Batch of N items was spilled without a spill file (seq=…); replay can never resolve
     it, counting N items as lost` → `…, so its N items are not delivered`.

   WARN дренажа при закрытии спилла (`Closing the spill buffer …`, `Skipping the in-flight drain …`,
   `Interrupted while draining …`) больше не говорит `counted lost`. Брошенный на дедлайне батч пишется
   строкой `Forced-shutdown budget expired with N items still in flight to <dst>; …` или
   `Interrupted while waiting for N items to <dst>; …` с исходом в хвосте — со спиллом и без.
6. **`Error` в записи — отказ экспортёра, а не потеря** (#134, ADR-0013). В 2.8 `Error`, брошенный
   хранилищем прямо из вызова записи, молча останавливал поток записи: курсор уходил за батч без учёта,
   а сессия жила без записи, держа слот `max-concurrent-exporters`, и в отказе не числилась. `Error` в
   failed future повторялся `retry-attempts` раз, и батч терялся — так каждый батч. Теперь сессия
   отказывает на `Error`, который сообщает сама запись (в том числе из асинхронной отправки
   HTTP-хранилищ и ES/OS, #129): экспортёр в отказе с этой причиной, батч перечитывается следующей
   сессией и учитывается в `discarded{reason="in_flight"}`, а без сохраняемого курсора — в `lost`.
   Обычным сбоем хранилища остаётся только `Error`, который стороннее хранилище само завернуло в своё
   исключение. Что делать — [«Отказ с причиной `Error`»](#отказ-с-причиной-error).
7. **Алерт [OnecLogEventsLost](#oneclogeventslost)** (#131) горит на любом росте `lost` и рассчитан на
   эту семантику. С приложением 2.8 он горел бы critical на каждом рестарте посреди сбоя хранилища —
   правила из `dev/prometheus/` обновляйте вместе с приложением.

Подробнее — [Метрика lost](#метрика-lost-безвозвратная-потеря-не-дубликаты).

---

## Апгрейд 2.8 → 2.9: graceful shutdown HTTP в `onec-log-server`

**Кого касается:** только `onec-log-server` (и тех, кто собирает свой сервер поверх его
`application.properties`). Приложений, которые просто держат стартер на classpath, это не касается —
в отличие от выведенного `spring.lifecycle.timeout-per-shutdown-phase` из соседнего раздела.

`server.shutdown` раньше не задавался, то есть действовал дефолт Spring Boot `immediate`: при
остановке веб-сервер закрывался сразу и незавершённые HTTP-запросы обрывались. Теперь в шипованном
`application.properties` задано `server.shutdown=graceful`.

**Что меняется.** Незавершённые запросы к UI и REST API дожидаются завершения. Окно дренажа — то же
выведенное `spring.lifecycle.timeout-per-shutdown-phase` (40 с по умолчанию), отдельного числа у
него нет и заводить его не нужно. Экспортёров это не касается: они останавливаются в предыдущей
фазе, и к началу дренажа очередь уже слита, а курсор сохранён.

**Долгие выгрузки.** `/api/events/export` с потолком `onec.log.query.max-export-records`
(1 000 000 по умолчанию) регулярно длиннее окна, поэтому дренажа ей не хватило бы. Такая выгрузка
в окно и не пытается уложиться: она **прекращается сама**, как только начинается остановка, — на
границе очередного пакета, не дожидаясь истечения окна. Клиент получает `503` с `Retry-After`,
если заголовки ещё не ушли, иначе `200` с неполным телом (незакрытый JSON-массив либо строка
`#ERROR: export aborted before completion` в CSV) — контракт неполной выгрузки описан в
[API](API.md).

Таймаута у выгрузки при этом по-прежнему нет: отмена срабатывает между пакетами, а время одного
уже отправленного запроса к хранилищу ничем не ограничено — на общий бюджет ответа заведён
отдельный issue #77. В Docker окно ещё короче: `stop_grace_period` (45 с) делится между
фазой экспортёров и дренажом, и под нагрузкой дренажу достаются секунды.

**Как это выглядит в логах.** Прекращённая выгрузка пишет о себе на уровне INFO — по этой строке
и опознаётся неполный ответ у клиента:

```
Export cancelled after 42000 record(s)
```

Штатный случай:

```
Commencing graceful shutdown. Waiting for active requests to complete
Graceful shutdown complete
```

Запрос не уложился в окно — две строки подряд, по ним ситуация и опознаётся:

```
Shutdown phase 2147482623 ends with 1 bean still running after timeout of 40000ms: [webServerGracefulShutdown]
Graceful shutdown aborted with one or more requests still active
```

**Как вернуть прежнее поведение.**

```properties
server.shutdown=immediate
```

---

## Апгрейд 2.8 → 2.9: ранний отказ выгрузки в CSV отдаётся статусом, а не строкой `#ERROR`

**Кого касается:** клиентов `GET /api/events/export?format=csv`, которые разбирают ответ на отказе.
JSON-выгрузки это не касается — её поведение не менялось.

**Что было.** Строка-сентинел `#ERROR: export aborted before completion` дописывалась при любом
отказе, включая тот, что случился **до** отправки первого байта. Её `flush()` при этом сам
коммитил ответ, поэтому клиент получал `200` со строкой заголовков и `#ERROR` даже тогда, когда
сервер ещё мог ответить честным статусом. JSON в той же ситуации отдавал `500`/`503`/`504`, то есть
форматы расходились, а `docs/API.md` описывал поведение JSON («Прерывание до первого байта
отдаётся обычным статусом … и тела выгрузки не содержит»).

**Что стало.** Сентинел пишется только тогда, когда ответ уже закоммичен и статус изменить нельзя.
Ранний отказ в CSV отдаётся тем же статусом, что и в JSON, и тела выгрузки не содержит.

**Почему это понадобилось сейчас.** Без этого прекращение выгрузки при остановке приложения (см.
раздел выше) не могло бы отдать `503` в CSV: сентинел коммитил ответ раньше, чем ветка статуса
успевала сработать.

**Что делать.** Клиент, различающий отказ по наличию `#ERROR`-строки, должен сначала проверять код
ответа: `200` — смотреть тело на признак неполноты, не-`200` — читать статус. Это ровно то, что
`docs/API.md` предписывал и раньше.

---

## Апгрейд 2.8 → 2.9: одновременных выгрузок не больше четырёх

**Кого касается:** всех, кто запускает `GET /api/events/export` больше чем в 4 потока —
скриптами выгрузки, планировщиками, несколькими операторами сразу.

**Что было.** Число одновременных выгрузок не ограничивалось ничем. Выгрузка пишет ответ синхронно
из потока Tomcat и держит его всё время обхода выборки (до миллиона записей пакетами по 1000, то
есть до тысячи последовательных запросов к хранилищу). Два десятка параллельных выгрузок занимали
два десятка потоков на минуты, две сотни — весь пул по умолчанию, и сервер переставал отвечать
целиком, включая `/actuator/health` и дашборд. Запросы при этом легитимны: эндпоинт доступен роли
`USER`, а `RateLimitFilter` выключен по умолчанию.

**Что стало.** Одновременно идёт не больше `onec.log.query.max-concurrent-exports` выгрузок (4 по
умолчанию). Запрос сверх лимита сразу получает `503` с `Retry-After: 10` и телом
`{"error": "All N concurrent export slot(s) are busy"}` — он **не** встаёт в очередь за слотом.
Отказ приходит до первого байта, поэтому усечённого файла клиент не получит и признак неполноты
тела (`docs/API.md`) тут ни при чём.

**Таймаута у выгрузки по-прежнему нет** — ограничена параллельность, а не длительность. Одиночная
выгрузка миллиона записей работает как раньше, сколько бы она ни шла. Почему именно так — ADR-0002.

**Что делать.** Клиент, дергающий выгрузку параллельно, должен обрабатывать `503` повтором через
`Retry-After`, а не считать его отказом хранилища. Отличать этот `503` от `503` по остановке сервера
следует по телу ответа: при совпадении «слоты заняты» и «сервер останавливается» первым срабатывает
лимит, и `Retry-After` будет `10`, а не `30`.

Если параллельных выгрузок штатно нужно больше — поднять `onec.log.query.max-concurrent-exports`,
соизмеряясь с `server.tomcat.threads.max` (200 по умолчанию): лимит существует, чтобы оставить
потоки остальным эндпоинтам. Тесноту видно по метрикам `onec_log_query_export_inflight` и
`onec_log_query_export_rejected_total`; в лог отказ пишется только на уровне DEBUG — WARN на каждый
отбитый запрос сам стал бы потоком без границ ровно под той нагрузкой, от которой лимит защищает.

⚠️ **`0` выключает проверку целиком** и возвращает исходный вектор исчерпания пула. Осмысленно
только там, где параллельность ограничена снаружи — обратным прокси или API-шлюзом. При `0` в лог
пишется предупреждение на старте.

---

## Апгрейд 2.8 → 2.9: `@Order` пользовательской `StorageFactory` сильнее ClickHouse

**Кого касается:** тех, кто объявляет собственный бин `StorageFactory` **с `@Order`** и держит
включённым `onec.log.clickhouse.enabled=true`. Конфигураций без своей фабрики это не касается:
выбор между стартерными бэкендами не изменился (ClickHouse 0 → Elasticsearch 10 → OpenSearch 20 →
Logstash 30 → Loki 40 → Alloy 50 → VictoriaLogs 60 → File 70), и `getBean(StorageFactory.class)`
отдаёт тот же класс, что и раньше, в любой комбинации.

**Что было.** Стартерная `clickHouseStorageFactory` была помечена `@Primary`, а `@Primary` в Spring
резолвится раньше любого `@Order`. Поэтому при включённом ClickHouse пользовательская фабрика с
`@Order(-100)` проигрывала ему, хотя порядок у неё меньше. Документированный способ расширения
`@Bean @Primary StorageFactory` в той же конфигурации вообще ронял контекст
(`NoUniqueBeanDefinitionException: more than one 'primary' bean found`) — issue #43.

**Что стало.** Единственный `@Primary`-бин стартера — экспортная фабрика `exportStorageFactory`, которая сама
выбирает бэкенд по `@Order` и возвращает выбранный бин. `@Primary` освободился для приложения:
пользовательская `@Bean @Primary StorageFactory` работает при любых бэкендах, а `@Order` меньше нуля
теперь выигрывает и у ClickHouse. Подробности и отвергнутые варианты — ADR-0003.

**Смена тихая.** Старт не падает, метрики не меняются, но экспорт уходит в другой бэкенд — события
начинают писаться в пользовательскую фабрику вместо ClickHouse.

**Что делать.** Найдите в приложении `@Bean`-методы, возвращающие `StorageFactory`, и посмотрите,
стоит ли на них `@Order`:

```bash
# в исходниках приложения, не в 1cexporter
grep -rn --include='*.java' -B4 "StorageFactory " src/main/java
```

Если фабрика была вспомогательной и рассчитывала уступать ClickHouse — уберите у неё `@Order` либо
задайте порядок больше нуля (`@Order(100)`). Если она и должна была выигрывать — ничего делать не
нужно, теперь так и происходит.

Проверить фактический выбор можно по логу старта: при нескольких включённых бэкендах стартер пишет
`WARN … Multiple storage backends enabled ([…]); export will use <класс фабрики>`. Почему выбрана
именно она, говорят строки уровнем выше:

- `INFO … Application-declared @Primary StorageFactory […] takes over the export factory` — выбор
  сделала ваша `@Primary`-фабрика;
- `INFO … Bean 'exportStorageFactory' is declared by the application` — вы заменили бин по имени;
- `WARN … Bean 'exportStorageFactory' … is not used for export: @Primary StorageFactory […] outranks
  it` — объявлены оба способа сразу, выиграла `@Primary`, а именованный бин не используется;
- ни одной из трёх — выбор сделан по `@Order`, то самое изменение, о котором этот раздел.

В списке кандидатов multi-backend WARN перечисляет все бины `StorageFactory`, кроме
`exportStorageFactory`, — ваша собственная фабрика попадёт туда наравне с бэкендами, хотя выключается
она не свойством, а удалением бина.

---

## Апгрейд 2.8 → 2.9: невалидный `scheduler-parallelism` роняет старт из любого источника

**Кого касается:** тех, у кого `onec.log.scheduler-parallelism` задан в файле конфигурации
(`application.yml` / `application.properties`, `spring.application.json`) и значение там невалидно —
не целое число, меньше 1 или больше 32767. Через `-D`, переменные окружения и командную строку
такое значение роняло старт и раньше; для них ничего не меняется.

**Что было.** 2.8 научился читать это свойство из файлов конфигурации — до 2.8 обработчик
окружения отрабатывал раньше их загрузки, и значение оттуда игнорировалось. Чтобы опечатка,
годами лежавшая в файле безвредно, не превратилась в падение старта внутри PATCH-релиза, 2.8 ввёл
временное исключение: значение из файла давало WARN и JVM-дефолт вместо отказа. Исключение было
объявлено миграционным со сроком 2.9.

**Что стало.** Исключения нет: невалидное значение роняет старт, откуда бы оно ни пришло. У одного
свойства одно поведение.

**Что вы увидите после апгрейда.** Вместо голого stacktrace — блок с разбором:

```
***************************
APPLICATION FAILED TO START
***************************

Description:

The configuration property 'onec.log.scheduler-parallelism' was set to 'abc', which the virtual
thread scheduler cannot use. It must be an integer between 1 and 32767.

Action:

Correct the value wherever it is set ... or remove it entirely to fall back to the JVM default
(the number of available processors).
```

Верхняя граница — предел планировщика виртуальных потоков (`ForkJoinPool.MAX_CAP`). Значение вроде
`100000` дошло бы до JVM и убило подсистему виртуальных потоков при первом же использовании
(`ExceptionInInitializerError`, далее `NoClassDefFoundError`), поэтому оно отвергается на старте.

**Что сделать до апгрейда.**

```bash
grep -rn "scheduler-parallelism" /path/to/config/
```

Убедитесь, что значение — целое в диапазоне 1…32767, либо закомментируйте строку, чтобы вернуться к
JVM-дефолту.

**Заодно.** Предупреждение о значении ниже количества доступных процессоров осталось, но больше не
привязано к источнику: раньше оно писалось только для значений из ранее игнорировавшихся источников,
теперь — для любого заниженного значения. Занижение само по себе не ошибка (так ограничивают
потребление CPU) — если оно осознанное, предупреждение можно игнорировать.

---

## Апгрейд 2.8 → 2.9: утрата `.storages.key` роняет старт вместо тихой замены ключа

**Кого касается:** тех, у кого `storages.json` содержит зашифрованные значения (`{enc}...`), а файл
ключа `.storages.key` рядом с ним отсутствует — например, том смонтировали заново, ключ не попал в
резервную копию или его удалили вручную.

**Что было.** `FieldEncryptor.forStoragesFile` при отсутствии ключа молча генерировал новый и писал
об этом `INFO` — неотличимо от нормального первого старта. Сервер поднимался, но ни одно
`{enc}`-значение новым ключом не расшифровывалось. Отказ проявлялся позже и не там: при первой
попытке подключиться к хранилищу — `Failed to decrypt field`.

**Что стало.** Если ключа нет, а `storages.json` существует и содержит `{enc}`-значения, старт
прерывается с сообщением, в котором названы оба файла и количество нерасшифровываемых полей.
Генерация нового ключа осталась штатной ровно там, где она и уместна: на первом старте и когда
зашифрованных значений нет.

**Что делать.**

1. **Ключ есть в резервной копии** — вернуть `.storages.key` рядом с `storages.json`
   (права `600`, владелец — пользователь сервиса) и запустить сервис обычным образом.
2. **Ключ утрачен безвозвратно** — секреты не восстановить, их придётся ввести заново. Очистите
   `{enc}`-значения в `storages.json` (поля `password`, `apiKey`, `bearerToken`,
   `truststorePassword`), запустите сервис и введите пароли через UI или `PUT /api/storages/{id}`.
3. **Нужно подняться прямо сейчас, а секреты ввести потом** — разовый запуск с
   `-Donec.log.security.allow-key-regeneration=true`: генерируется новый ключ, старые
   `{enc}`-значения остаются нечитаемыми. Список хранилищ при этом **не теряется** — нерасшифрованные
   секреты сохраняются на диске в исходном виде (в логе на каждый — `WARN` с именем поля и
   хранилища), так что после возврата правильного ключа они снова читаются. Хранилища с такими
   секретами не подключаются, пока секреты не перевведены. Флаг предназначен для одного запуска — не
   прописывайте его в юнит systemd или в Dockerfile, иначе следующая утрата ключа снова пройдёт
   незамеченной.

> **До 2.9 этот сценарий разрушал конфигурацию.** Загрузка `storages.json` прерывалась на первом
> нерасшифровываемом секрете, в памяти оставались только хранилища, распарсенные до него, и первое же
> сохранение или удаление через UI перезаписывало файл этим усечённым списком — остальные хранилища
> исчезали с диска. Если вы уже проходили через утрату ключа на 2.8 или раньше, сверьте
> `storages.json` с резервной копией **до** первой правки через UI.

**Проверка:**

```bash
ls -l /path/to/storages.json /path/to/.storages.key
grep -c '"{enc}' /path/to/storages.json   # сколько полей зашифровано
```

---

## `storages.json` не читается: сохранение и удаление отключены

**Симптом:** при старте в логе
`Failed to load storages from <path> — N storage(s) were read before the failure`, а любая попытка
сохранить или удалить хранилище возвращает **503** с текстом
`Refusing to write <path>: it could not be read at start-up…`. Список хранилищ в UI пуст или неполон.

**Что произошло.** Разбор файла оборвался: чаще всего это обрезанный или недописанный JSON (копирование
на ходу, восстановление из бэкапа, ручная правка), реже — несовместимая структура. То, что успели
прочитать, осталось в памяти; остальное — нет.

**Почему запись запрещена.** Карта в памяти после неполного чтения — это **частичный вид файла**, и
запись такого списка стирает всё, что прочитать не удалось. Раньше так и происходило: ошибка
логировалась и глоталась, а первое же сохранение через UI перезаписывало `storages.json` одним новым
хранилищем. Пустая карта и «хранилищ нет» неразличимы, но разрушительна только первая, поэтому запись
теперь отказывается выполняться до перезапуска.

**Не путать с отказом миграции секретов.** Отдельное сообщение
`Could not re-write <path> to encrypt plain-text secrets` означает противоположное: файл прочитан
целиком и корректен, сломалась только попытка перезаписать его с зашифрованными секретами (нет
места, права, `storages.json.tmp` занят). Сохранение при этом **не** блокируется — список в памяти
полный, писать его безопасно; секреты остаются на диске в открытом виде до первого успешного
сохранения. Перезапуск не требуется, достаточно устранить причину отказа записи.

**Что делать.**

1. Найти причину в стектрейсе ERROR: `JsonEOFException`/`JsonParseException` — файл обрезан;
   `MismatchedInputException` — не тот формат (например, объект вместо массива).
2. Проверить файл: `python3 -m json.tool /path/to/storages.json > /dev/null` — покажет позицию обрыва.
3. Восстановить из резервной копии либо починить вручную. Рядом может лежать `storages.json.tmp` от
   прерванной записи — он **не** является корректной копией, атомарный `move` его как раз и защищает;
   ориентироваться на него не надо.
4. Перезапустить сервис. Флаг снимается только успешной загрузкой при старте — на горячую он не
   сбрасывается намеренно, чтобы «оно само прошло» не стало сценарием.

**Проверка после перезапуска:**

```bash
grep -c '"id"' /path/to/storages.json     # сколько хранилищ в файле
curl -su user:pass http://localhost:8080/api/storages | python3 -m json.tool | grep -c '"id"'
```

Числа должны совпадать. Если в файле их больше, чем отдаёт API, — перезапуск был выполнен до починки
файла, и сохранять что-либо через UI по-прежнему нельзя.

---

## Апгрейд 2.8 → 2.9: `exporters[].lastExport` отдаётся как ISO-8601 `Instant`

**Кого касается:** внешних потребителей `GET /api/status` и WebSocket `/topic/status`, читающих поле
`exporters[].lastExport`. Встроенный дашборд обновлён вместе с сервером и дополнительных действий не
требует.

**Что было.** Сервер форматировал `lastExport` готовой русской строкой относительного времени в
своей локали (`"5 сек назад"`, `"2 мин назад"`) или пустой строкой `""`, если экспортёр ещё ничего
не переносил. Из значения нельзя было посчитать лаг, отсортировать или сравнить даты, а в браузере
оно не обновлялось между снимками.

**Что стало.** `exporters[].lastExport` отдаётся как машиночитаемый `Instant` в формате ISO-8601
UTC (например `"2026-12-03T09:45:00.123Z"`) или `null`, когда экспортёр ещё не экспортировал
события в текущей сессии процесса — единообразно с `exporters[].failureSince`. Встроенный дашборд
пересчитывает относительное время на клиенте каждую секунду без нового запроса, показывает точное
время в часовом поясе браузера в подсказке и сортирует колонку по времени.

**Что делать.** Если внешний скрипт или мониторинг разбирает `exporters[].lastExport`, переведите
его на парсинг ISO-8601 UTC и обработку `null` вместо пустой строки.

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

**Что увидите:** при значении меньше количества доступных процессоров — WARN на старте. В 2.8 он
писался только для значений из ранее игнорировавшихся источников; с 2.9 предупреждение
источником не ограничено, но текст про миграцию из него убран.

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
при первом же использовании (`ExceptionInInitializerError`, далее `NoClassDefFoundError`). Из `-D`/env/CLI такое значение
приводит к отказу старта — для этих источников поведение не менялось.

Это послабление было временным и **снято в 2.9**: там невалидное значение роняет старт из любого
источника — см. раздел «Апгрейд 2.8 → 2.9: невалидный `scheduler-parallelism` роняет старт из любого
источника» выше. Если вы идёте с 2.7 сразу на 2.9, послабления не будет вовсе, поэтому опечатки
надо исправить до обновления.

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

`onec_log_cursor_failures_total` существует с первой сессии (пре-сид, значение `0`); пустой вывод
означает, что метрики нет вообще. Ненулевое значение — это **попытки**: каждый ретрай сохранения
курсора считается отдельно, поэтому лежащее хранилище курсора даёт равномерный рост без потери
данных. Потеря курсора выглядит иначе — строкой `Could not persist final cursor watermark` в логе
при остановке (рестарт перечитает с прошлого курсора: дубли, не пропуски).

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
4. Дать дождаться остановки **всем трём** границам — они независимы, и самая короткая из них
   определяет исход. Бюджет остановки экспортёров = `shutdownGracefulTimeoutSec +
   shutdownForceTimeoutSec` (35 с по умолчанию):
   - **JVM.** Standalone-режим (`com.onec.log.manager.Program`) удерживает процесс до конца
     `stop()` сам — shutdown-хук ждёт главный поток, а не завершается сразу после сигнала.
   - **Spring.** В `onec-log-server` менеджер останавливает `SmartLifecycle`, и лимит на **каждую**
     фазу задаёт `spring.lifecycle.timeout-per-shutdown-phase`. Дефолт Spring (30 с) короче бюджета:
     контекст закрылся бы на недописанных батчах с `Shutdown phase ... ends with 1 bean still
     running after timeout of ...ms`. Стартер выводит значение из бюджета сам
     (`graceful + force + 5 с`), поэтому специально настраивать его не нужно; заданное явно значение
     стартер не трогает — за его согласованность с бюджетом отвечает тот, кто задал.

     Фаз остановки две, и они идут последовательно, по убыванию фазы `SmartLifecycle`:
     сначала экспортёры (`ExportersManager`, `DEFAULT_PHASE`), затем дренаж незавершённых
     HTTP-запросов (`server.shutdown=graceful`), затем остановка Tomcat. Курсор и очередь целиком
     принадлежат первой фазе — до второй экспортёры уже закрыты.
   - **Супервизор.** `docker stop -t` / Compose `stop_grace_period` / systemd `TimeoutStopSec`
     ограничивают **сумму обеих фаз**, а не бюджет экспортёров. Формально худший случай — до 80 с
     при значениях по умолчанию, и заданные в `compose.yaml`/`compose.hub.yaml` 45 с его не
     покрывают: это осознанный выбор, а не недосмотр. Экспортёры дренируются первыми и в 45 с
     укладываются всегда, а SIGKILL в остатке окна приходит уже по HTTP-дренажу — теряется только
     недокачанный ответ, ровно как при `server.shutdown=immediate`. Обратная сторона: под нагрузкой
     (дренаж очереди все 35 с) HTTP-дренажу достаются секунды.

     Единственное, чего допускать нельзя, — таймаут супервизора **короче бюджета экспортёров**:
     тогда SIGKILL приходит на середине дренажа очереди, со всеми последствиями окна выше.

   Из трёх границ автоматически подстраивается только вторая. Поднимая `onec.log.shutdown.*`,
   проверяйте таймаут супервизора — иначе фикс упрётся в него.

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
инкрементирует счётчик `onec_log_reader_rotation_forced_total` (тег `file`), на который настроен
алерт [OnecLogReaderRotationForced](#oneclogreaderrotationforced).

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

## Наблюдатели файлов: гибель и лимит inotify

С 2.9 экспортёр наблюдает все папки через одно общее наблюдение на процесс (`FolderWatchHub`, поток
`folder-watch`, ADR-0019). Это один `WatchService`, то есть один экземпляр inotify, при любом числе баз. Читать
журнал можно и без наблюдения, но тогда кое-что перестаёт происходить само:

| Подписчик | Что делает | Если наблюдения нет |
|---|---|---|
| Каталог кластера (`ClstWatcher`, поток `ClstWatcher-<папка>`) | перечитывает `1CV8Clst.lst`, заводит и останавливает экспортёры баз | новые базы кластера не экспортируются, удалённые не останавливаются; остальные экспортируются дальше |
| Папка журнала базы (читатель журнала) | будит читатель, когда меняется `.lgp` или очередь событий переполнилась | новые события приходят с задержкой до `readingTimeout` (5 с) плюс пауза простоя; ничего не теряется |

Удаление читаемого `.lgp` не отслеживается (#161). Читатель дочитывает удалённый файл через открытый
дескриптор и переходит к следующему файлу по имени (на Windows файлы `.lgp`/`.lgf` с 2.9 открываются
через NIO `Files.newInputStream` с `FILE_SHARE_DELETE`, поэтому читатель не блокирует их удаление или
переименование, #163). Если на Linux или macOS файл подменили другим с тем же именем, читатель замечает
это по ключу файла, когда дочитает прежний:

```
WARN  ... The .lgp file '<имя>' was replaced by another file with the same name. Reading the new file from the start: events it shares with the replaced one are exported twice.
```

Проверка замены под тем же именем идёт, только когда более нового файла в папке нет; на Windows её нет
(`BasicFileAttributes.fileKey()` там возвращает `null`).

**Строки журнала.**

```
ERROR ... Could not create the folder watch: <причина>. Log folders are read by polling once per readingTimeout, and cluster folders are not watched until the manager is restarted.
ERROR ... The folder watch stopped unexpectedly. Log folders are read by polling once per readingTimeout, and cluster folders are not watched until the manager is restarted.
WARN  ... Registering the folder <папка> with the folder watch did not finish within 5 s: its thread may be stuck on an unresponsive network share, which delays every watched folder.
WARN  ... Closing the folder watch did not finish within 5 s: its thread may be stuck on an unresponsive network share. Stopping goes on without waiting for it.
ERROR ... A folder watch registration step failed
ERROR ... Handling a change in the watched folder <папка> failed
ERROR ... Failed to read info bases from <папка>/1CV8Clst.lst; watching goes on, the next change of the file is read again
ERROR ... Lost the watch on <папка>: <причина> — attempting to re-register
ERROR ... Giving up watching <папка> after 5 failed re-registration attempts. ...
ERROR ... Watching <папка> stopped unexpectedly: <причина>. Changes to 1CV8Clst.lst will no longer be picked up until ...
ERROR ... Watching <папка> broke while closing
WARN  ... Lost the watch on the log folder <папка>: <причина>. New events are picked up by polling once per readingTimeout (<N> ms) instead of right away.
ERROR ... Watching the log folder <папка> broke: <причина>. New events are picked up by polling once per readingTimeout (<N> ms) instead of right away.
```

- **Первые две строки** значат, что общее наблюдение мертво: оно не создалось на старте или его поток вышел не по
  остановке. Вторая строка — со стектрейсом. Первая — без него, когда причина в среде, например исчерпан лимит
  экземпляров inotify; неожиданную причину она пишет со стектрейсом и без текста причины:
  `Could not create the folder watch. Log folders …`. Перезапуска нет. В деталь `watchersDead` `/actuator/health`
  попадает число всех каталогов кластеров (конкретные пути — в строках журнала ниже), каждый подписчик пишет свою
  строку, сессии не отказывают.
- **Третья и четвёртая** значат, что поток JDK, через который идут все регистрации, не ответил за 5 с. Почти всегда
  причина — недоступная сетевая папка. Регистрация считается потерянной: читатель пишет WARN `… registering the
  folder did not finish within 5 s`, наблюдатель кластера подписывается заново. Остановка менеджера идёт дальше.
  Пока поток висит, события не приходят ни для одной папки.
- **Пятая** — сбой шага регистрации, со стектрейсом, например `Error` из регистрации папки. Подписчики этой папки
  сразу теряют подписку с настоящей причиной: читатель пишет WARN `Lost the watch on the log folder …`, наблюдатель
  кластера подписывается заново. Остальные папки наблюдаются дальше.
- **Шестая** — сбой обработчика одного подписчика. Остальные подписчики событие получили, наблюдение живо.
- **Седьмая** — сбой обработки одного изменения файла кластера. Наблюдение живо, прежний состав баз остаётся,
  следующее изменение файла читается заново (ADR-0018). Если строка повторяется на каждом изменении, файл в виде,
  который разбор не понимает: состав кластера не обновится, пока файл не починят, и health этого не показывает
  (#162).
- **Восьмая–десятая** — наблюдение за каталогом кластера:
  - восьмая — подписка потеряна: каталог пропал, регистрация не удалась или не ответила. Наблюдатель пробует
    подписаться заново 5 раз с растущей паузой и после успеха перечитывает файл;
  - девятая — попытки исчерпаны;
  - десятая — гибель по другой причине: поток `ClstWatcher-<папка>` вышел не по закрытию или общее наблюдение
    мертво.

  После девятой и десятой число потерянных наблюдателей растёт в детали `watchersDead` `/actuator/health`, а
  конкретный каталог указан в этих строках журнала.
- **Одиннадцатая** — `Error` в потоке наблюдения за кластером, пока его закрывают: остановка менеджера, повторная
  регистрация или удаление папки. Гибелью не считается: наблюдение и так кончается.
- **Строки `log folder`** пишет читатель журнала с MDC сессии, поэтому по ним видно базу:
  - WARN — потеря подписки или отказ создания общего наблюдения, то есть причина среды;
  - ERROR одной строкой с причиной — гибель общего наблюдения или неожиданный отказ его создания; стектрейс — в
    его собственной строке.

  Сессия не отказывает. Подписка заново не ставится: её поставит следующая сессия экспортёра.

Негодная запись базы в `1CV8Clst.lst` — недопустимый путь, блок вместо пути или имени — не гибель:
`WARN Skipping malformed info base entry at index N`, запись пропускается, остальные базы на месте.

**Причины.**

- **Лимиты inotify (Linux).**
  - Экземпляр inotify у экспортёра один на процесс, поднимать `fs.inotify.max_user_instances` ради него не нужно.
    Этот лимит — 128 на пользователя по умолчанию, и в контейнере без user namespace он общий с процессами хоста
    под тем же uid. Если экземпляры съели другие процессы, общее наблюдение не создаётся: первая строка,
    `IOException: User limit of inotify instances reached or too many open files`.
  - Каждой папке — папке журнала или каталогу кластера — нужна одна watch. Их лимит `fs.inotify.max_user_watches`:
    от 8192, а с ядра 5.11 — до 1 048 576 в зависимости от памяти. Если watches кончились, регистрация папки не
    удаётся: `Lost the watch … : java.io.IOException: User limit of inotify watches reached`.
- **Каталог пропал** — удалён, переименован, отмонтирован: `the watch key is no longer valid`. Задевает только эту
  папку.
- **Сетевые шары.**
  - На CIFS/NFS inotify не видит изменений, сделанных с другой машины: наблюдение живо, но молчит. Читатель журнала
    тогда живёт опросом раз в `readingTimeout`, а состав кластера обновляется только при изменении файла с этой же
    машины.
  - Повисшая шара держит поток JDK общего наблюдения, и тогда события не приходят ни для одной папки (третья
    строка).
- **Windows.** После переполнения буфера событий JDK 25 оставляет ключ валидным, но глухим (JDK-8171432). Общее
  наблюдение на переполнении регистрирует папку заново, поэтому это ему не мешает. На стенде Windows не проверено.

**Что делать.**

1. Проверить лимиты и кто держит экземпляры inotify. У процесса экспортёра экземпляр должен быть один:
   ```bash
   sysctl fs.inotify.max_user_instances fs.inotify.max_user_watches
   # экземпляры inotify по процессам
   find /proc/*/fd -lname 'anon_inode:inotify' 2>/dev/null | cut -d/ -f3 | sort | uniq -c | sort -rn | head
   ```
2. Если экземпляров или watches не хватило, поднять лимит на хосте:
   ```bash
   sysctl -w fs.inotify.max_user_watches=524288
   echo 'fs.inotify.max_user_watches=524288' > /etc/sysctl.d/90-onec-log.conf
   ```
   Для экземпляров — так же, `fs.inotify.max_user_instances`.
3. Повисшая шара: вернуть её или отмонтировать. После этого события снова приходят сами. Читатели, чья
   регистрация потерялась, живут опросом до следующей сессии экспортёра. Наблюдатель кластера подписывается заново
   сам, если шара ожила раньше, чем кончились его попытки (около минуты).
4. Общее наблюдение мертво — помогает только рестарт сервиса. Наблюдение за кластером, умершее при живом общем,
   восстанавливают рестарт или повторное сохранение регистрации папки (`PUT /api/exporters/{id}`, страница
   экспортёров). Папку из файла конфигурации поднимает только рестарт.

---

## `onec_log_parser_data_dropped_characters_total` > 0: узел журнала больше лимита буфера

**Симптом:** в логе WARN
`Discarded N buffered characters in file <path> at position <pos>: a single node exceeded the pending-data limit`,
счётчик `onec_log_parser_data_dropped_characters_total` (тег `file`) ненулевой,
`onec_log_parser_errors_total` растёт с `reason="oversized"`, экспортёр в отказе: на дашборде
«Ошибка» с причиной `OversizedNodeException: Pending data exceeded max size (…), discarded N
buffered characters to prevent OOM`.

**Что произошло.** Парсер собирает узел `{...}` целиком в памяти и обрывается, если один узел
перерос лимит незавершённых данных (10 МБ). Буфер сбрасывается — альтернатива ему OOM всего
процесса. Счётчик показывает **объём безвозвратно потерянных символов лога**, а не фильтрацию:
эти данные событиями так и не стали и в хранилище не попадут.

Узел бывает и в словаре `1Cv8.lgf` (с 2.9, #147): тогда `<path>` в WARN — путь к `1Cv8.lgf`, метка
`file` у счётчиков — тоже полный путь. Чтение словаря доходит до такого узла на старте сессии, когда
дочитывает словарь до позиции курсора, или позже, когда ищет ссылку, которой ещё нет в кеше. Во втором
случае перед записью отказа — строка конвертера `Resolving the references of the event at position …
broke: LogParseException: Oversized node in LGF file: <путь> …` (раздел
[Сбой чтения `1Cv8.lgf`](#сбой-чтения-1cv8lgf)). До 2.9 узел
`.lgf` считался обычной ошибкой чтения (`reason="read"`, без сброшенных символов и без WARN), а каждое
событие с новой ссылкой до конца сессии терялось как битая запись.

**Состояние самоподдерживающееся.** Следующая сессия начинает с того же места — с сохранённого
курсора, а в режиме архива с начала журнала, — упирается в тот же узел и падает снова: отказ
экспортёра (полная запись ERROR в логе, рост `onec_log_manager_exporters_errors_total`) → пауза
повторной попытки → та же сессия. В обычном режиме причина снимается лишь на мгновение, пока новая
сессия открывает журнал и доходит до узла, поэтому гейдж `onec_log_manager_exporters_failing` её
практически держит, и `OnecLogExportersFailing` срабатывает. В режиме архива каждая попытка
перечитывает и заново отправляет в хранилище всё, что перед узлом, гейдж мигает, и надёжный
сигнал — алерт `OnecLogParserDataDropped` ([слепое пятно гейджа](#слепое-пятно-гейджа)).
Продвижения по файлу не происходит, то есть **встают и все события после проблемного узла**, а не
только он сам. Отличить этот цикл от обычного флапа можно по постоянству `position` в WARN: он не
меняется от перезапуска к перезапуску.

**Лечение сегодня — только обход файла.** Лимит (`DEFAULT_MAX_PENDING_DATA_SIZE`,
`BracketsListReader`) — константа времени компиляции, настройки для него нет; ни один параметр
`onec.log.*` на него не влияет. Варианты:

1. Убедиться, что узел действительно аномален: `position` из WARN — где чтение остановилось, конец
   накопленного; сам узел начинается раньше, `N` — сколько символов было накоплено до сброса.
   Легитимное событие 1С такого размера — это, как правило, гигантское поле `Data` (выгрузка/дамп в
   комментарии события). Записи `1Cv8.lgf` короткие, и узел такого размера там почти наверняка —
   незакрытая запись, после которой всё дописанное стало частью одного узла.
2. Вывести файл из работы: перенести проблемный `.lgp` из рабочего каталога и, если его содержимое
   нужно, разобрать отдельным архивным прогоном на копии каталога с пересобранным лимитом.
3. Сдвинуть курсор вручную за проблемную позицию (см. раздел про курсорные таблицы выше) —
   тогда сессия пойдёт дальше, потеряв узел осознанно. Только в обычном режиме: в режиме архива
   курсор не читается, каждая сессия начинает журнал с начала, и остаётся вариант 2.

Если узел в `1Cv8.lgf`, варианты 2 и 3 не помогут: словарь нужен каждому событию, а курсор по нему не
движется. Лечится только сам `1Cv8.lgf`: восстановить его из резервной копии каталога журнала или
найти и исправить незакрытую запись — на копии и при остановленном экспортёре.

**Почему не автоматически.** Пропуск ядовитых записей (`PoisonPositions`, `MAX_POISON_RESTARTS`)
обслуживает только таймаут резолва ссылок: он опирается на позицию **события**, а здесь событие не
состоялось вовсе, и позиция известна лишь как «начало отброшенного буфера». Подключение oversized к
пропуску ядовитых записей и вынесение лимита в конфигурацию — отдельная задача; до неё цикл перезапусков лечится
вручную по пунктам выше.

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

### Репликация образа Harbor → Docker Hub

CI (`build-push-app-image`) логинится и пушит только в Harbor. Зеркалирование в публичный
репозиторий `nabi911/onec-log-server` на Docker Hub настроено **вне репозитория** (правило
репликации в Harbor): образ и его cosign-подпись (`sha256-<digest>.sig`) появляются на Docker Hub
автоматически через 2–3 минуты после публикации в Harbor.

По умолчанию репликация переносит все теги репозитория, включая служебные staging-теги `ci-<job_id>`
из фазы 1 push'а. Фильтрация `ci-*` (если решено не публиковать их наружу) настраивается в том же
правиле репликации Harbor, не в `.gitlab-ci.yml`.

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

**Симптом E — деталь `watchersDead` у компонента `exporters`.** Число каталогов кластеров, наблюдение за которыми
потеряно (сами пути — в журнале сервера): состав кластера не обновляется, экспорт известных баз идёт, статус остаётся `UP`. Почему и что
делать — [Наблюдатели файлов](#наблюдатели-файлов-гибель-и-лимит-inotify).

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
# 0 = CLOSED, 1 = OPEN, 2 = HALF_OPEN, NaN — у экспортёра нет сессии.
# Хранилища — по серии на экспортёр (destination, exporter, qualifier), сервисы запросов — name="*-query".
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
