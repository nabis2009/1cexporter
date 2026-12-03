/**
 * Dashboard — fetch status via REST + subscribe to WebSocket updates.
 */
(function () {
  'use strict';

  var currentSort = { field: null, asc: true };
  var filterText = '';
  var lastExporters = [];

  const statusBadge = {
    RUNNING:    { css: 'badge-success', label: 'Активен' },
    WAITING:    { css: 'badge-info',    label: 'Ожидание' },
    PAUSED:     { css: 'badge-warning', label: 'Пауза' },
    NO_STORAGE: { css: 'badge-warning', label: 'Нет хранилища' },
    ERROR:      { css: 'badge-error',   label: 'Ошибка' },
    IDLE:       { css: 'badge-muted',   label: 'Завершён' }
  };

  // X-Requested-With обязателен для фоновых запросов к /api/**: без него сервер отвечает на
  // истёкший сеанс 401 с заголовком WWW-Authenticate: Basic, и браузер открывает поверх страницы
  // собственное окно входа (#101).
  var XHR_HEADERS = { 'X-Requested-With': 'XMLHttpRequest' };

  function formatNumber(n) {
    return n != null ? n.toLocaleString('ru-RU') : '0';
  }

  function formatRate(n) {
    if (n == null || n === 0) return '0';
    if (n >= 10) return Math.round(n).toLocaleString('ru-RU');
    return n.toLocaleString('ru-RU', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
  }

  function formatFailureMeta(since, consecutiveFailures) {
    var parts = [];
    if (since) {
      var date = new Date(since);
      if (!isNaN(date.getTime())) {
        parts.push('с ' + date.toLocaleString('ru-RU'));
      }
    }
    if (consecutiveFailures != null) {
      parts.push('попыток: ' + consecutiveFailures);
    }
    return parts.join(' · ');
  }

  var relativeTimeFormat =
    typeof Intl !== 'undefined' && typeof Intl.RelativeTimeFormat === 'function'
      ? new Intl.RelativeTimeFormat('ru-RU', { style: 'short', numeric: 'always' })
      : null;

  function parseTimestampMs(value) {
    if (typeof value !== 'string' || value === '') return null;
    var ms = Date.parse(value);
    return isNaN(ms) ? null : ms;
  }

  function formatRelativeTime(timestampMs, nowMs) {
    var seconds = Math.max(0, Math.floor((nowMs - timestampMs) / 1000));
    if (seconds < 60) {
      return relativeTimeFormat
        ? relativeTimeFormat.format(-seconds, 'second')
        : seconds + ' сек назад';
    }
    var minutes = Math.floor(seconds / 60);
    if (minutes < 60) {
      return relativeTimeFormat
        ? relativeTimeFormat.format(-minutes, 'minute')
        : minutes + ' мин назад';
    }
    var hours = Math.floor(minutes / 60);
    if (hours < 24) {
      return relativeTimeFormat
        ? relativeTimeFormat.format(-hours, 'hour')
        : hours + ' ч назад';
    }
    var days = Math.floor(hours / 24);
    return relativeTimeFormat
      ? relativeTimeFormat.format(-days, 'day')
      : days + ' д назад';
  }

  function createLastExportElement(iso) {
    var el = document.createElement('time');
    el.className = 'exporter-last';
    var ms = parseTimestampMs(iso);
    if (ms !== null) {
      var date = new Date(ms);
      el.setAttribute('datetime', date.toISOString());
      el.setAttribute('data-last-export-ms', String(ms));
      el.textContent = formatRelativeTime(ms, Date.now());
      el.title = date.toLocaleString('ru-RU');
    }
    return el;
  }

  function refreshLastExportCells() {
    var now = Date.now();
    var cells = document.querySelectorAll('#exportersBody .exporter-last[data-last-export-ms]');
    for (var i = 0; i < cells.length; i++) {
      var ms = Number(cells[i].getAttribute('data-last-export-ms'));
      if (!isNaN(ms)) {
        var next = formatRelativeTime(ms, now);
        if (cells[i].textContent !== next) {
          cells[i].textContent = next;
        }
      }
    }
  }

  /* ── KPI cards ── */

  function updateKpi(data) {
    document.getElementById('kpiProcessed').textContent = formatNumber(data.processedEvents);
    document.getElementById('kpiSpeed').textContent = formatRate(data.eventsPerSecond) + ' / с';
    document.getElementById('kpiErrors').textContent = formatNumber(data.lostEvents);
    document.getElementById('kpiRunning').textContent = formatNumber(data.activeExporters);
    document.getElementById('kpiWaiting').textContent = formatNumber(data.waitingExporters);
    document.getElementById('kpiTotal').textContent = formatNumber(data.totalExporters);

    // Плитка красная только когда есть что показывать: постоянно красный ноль приучает к красному
    // на здоровой системе, постоянно серое число прячет единственное, ради чего плитка заведена.
    var failing = data.failingExporters || 0;
    var failingEl = document.getElementById('kpiFailing');
    failingEl.textContent = formatNumber(failing);
    failingEl.classList.toggle('metric-card__value--error', failing > 0);
  }

  /* ── Exporters table ── */

  var numericFields = { eventsPerSecond: true, queueFill: true };
  var dateFields = { lastExport: true };

  function sortExporters(exporters) {
    if (!currentSort.field) return exporters;
    var field = currentSort.field;
    var asc = currentSort.asc;
    var sorted = exporters.slice();
    sorted.sort(function (a, b) {
      var va = a[field], vb = b[field];
      var cmp;
      if (numericFields[field]) {
        if (va == null) va = 0;
        if (vb == null) vb = 0;
        cmp = va - vb;
      } else if (dateFields[field]) {
        var ta = parseTimestampMs(va);
        var tb = parseTimestampMs(vb);
        if (ta === tb) cmp = 0;
        else if (ta === null) cmp = -1;
        else if (tb === null) cmp = 1;
        else cmp = ta - tb;
      } else {
        if (va == null) va = '';
        if (vb == null) vb = '';
        cmp = String(va).localeCompare(String(vb), 'ru');
      }
      return asc ? cmp : -cmp;
    });
    return sorted;
  }

  function filterExporters(exporters) {
    if (!filterText) return exporters;
    return exporters.filter(function (exp) {
      return (exp.name || '').toLowerCase().includes(filterText);
    });
  }

  function renderRows(list) {
    var tbody = document.getElementById('exportersBody');
    if (!list || list.length === 0) {
      tbody.textContent = '';
      var tr = document.createElement('tr');
      var td = document.createElement('td');
      td.setAttribute('colspan', '6');
      td.className = 'text-muted';
      td.style.textAlign = 'center';
      td.textContent = 'Нет активных экспортеров';
      tr.appendChild(td);
      tbody.appendChild(tr);
      return;
    }

    tbody.textContent = '';
    list.forEach(function (exp) {
      var badge = statusBadge[exp.status] || statusBadge.IDLE;
      var qPct = Math.round((exp.queueFill || 0) * 100);
      var barClass = 'table-progress__bar';
      if (qPct >= 90) barClass += ' table-progress__bar--critical';
      else if (qPct >= 70) barClass += ' table-progress__bar--warning';

      var tr = document.createElement('tr');

      var td1 = document.createElement('td');
      var span1 = document.createElement('span');
      span1.className = 'exporter-name';
      span1.textContent = exp.name;
      td1.appendChild(span1);
      // Причина отказа — под именем, а не в отдельной колонке: она есть только у сломанных
      // экспортёров, и колонка ради них была бы пустой у всех остальных. title дублирует текст
      // целиком — в ячейке он обрезается.
      if (exp.lastError) {
        var errDiv = document.createElement('div');
        errDiv.className = 'exporter-error';
        errDiv.textContent = exp.lastError;
        errDiv.title = exp.lastError;
        td1.appendChild(errDiv);
        var meta = formatFailureMeta(exp.failureSince, exp.consecutiveFailures);
        if (meta) {
          var metaDiv = document.createElement('div');
          metaDiv.className = 'exporter-error-meta';
          metaDiv.textContent = meta;
          metaDiv.title = meta;
          td1.appendChild(metaDiv);
        }
      }
      tr.appendChild(td1);

      var td2 = document.createElement('td');
      var span2 = document.createElement('span');
      span2.className = 'exporter-speed font-mono';
      span2.textContent = formatRate(exp.eventsPerSecond) + ' / с';
      td2.appendChild(span2);
      tr.appendChild(td2);

      var td3 = document.createElement('td');
      var span3 = document.createElement('span');
      span3.className = 'badge ' + badge.css;
      span3.textContent = badge.label;
      td3.appendChild(span3);
      tr.appendChild(td3);

      var td4 = document.createElement('td');
      var progressDiv = document.createElement('div');
      progressDiv.className = 'table-progress';
      var barDiv = document.createElement('div');
      barDiv.className = barClass;
      barDiv.style.width = qPct + '%';
      progressDiv.appendChild(barDiv);
      var labelSpan = document.createElement('span');
      labelSpan.className = 'table-progress__label';
      labelSpan.textContent = qPct + '%';
      progressDiv.appendChild(labelSpan);
      td4.appendChild(progressDiv);
      tr.appendChild(td4);

      var td5 = document.createElement('td');
      var span5 = document.createElement('span');
      span5.className = 'exporter-storage';
      span5.textContent = exp.storage || '';
      td5.appendChild(span5);
      tr.appendChild(td5);

      var td6 = document.createElement('td');
      td6.appendChild(createLastExportElement(exp.lastExport));
      tr.appendChild(td6);

      tbody.appendChild(tr);
    });
  }

  function applyFilterAndSort() {
    var filtered = filterExporters(lastExporters);
    var sorted = sortExporters(filtered);
    renderRows(sorted);
  }

  function renderExporters(exporters) {
    lastExporters = exporters || [];
    applyFilterAndSort();
  }

  /* ── Sort & filter handlers ── */

  document.addEventListener('click', function (e) {
    var th = e.target.closest('.sortable');
    if (!th) return;
    var field = th.getAttribute('data-sort');
    if (currentSort.field === field) {
      currentSort.asc = !currentSort.asc;
    } else {
      currentSort.field = field;
      currentSort.asc = true;
    }
    var allTh = document.querySelectorAll('.sortable');
    allTh.forEach(function (el) {
      el.classList.remove('sort-asc', 'sort-desc');
    });
    th.classList.add(currentSort.asc ? 'sort-asc' : 'sort-desc');
    applyFilterAndSort();
  });

  document.getElementById('exporterFilter').addEventListener('input', function (e) {
    filterText = e.target.value.toLowerCase().trim();
    applyFilterAndSort();
  });

  /* ── Alerts ── */

  function renderAlerts(data) {
    var container = document.getElementById('alertsContainer');
    var html = '';
    if (data.lastError) {
      html +=
        '<div class="alert alert--error">' +
        '  <span class="alert__icon material-symbols-sharp">error</span>' +
        '  <div>' +
        '    <div class="font-medium" style="margin-bottom:4px">Ошибка экспорта</div>' +
        '    <span class="alert__text">' + escapeHtml(data.lastError) + '</span>' +
        '  </div>' +
        '</div>';
    }
    if (data.watchersReadFailed > 0) {
      html +=
        '<div class="alert alert--warning">' +
        '  <span class="alert__icon material-symbols-sharp">warning</span>' +
        '  <div>' +
        '    <div class="font-medium" style="margin-bottom:4px">Сбой чтения 1CV8Clst.lst</div>' +
        '    <span class="alert__text">Не удалось прочитать файл кластера у ' + escapeHtml(String(data.watchersReadFailed)) + ' наблюдателей — новые и удалённые ИБ не подхватываются. Подробности в журнале сервера.</span>' +
        '  </div>' +
        '</div>';
    }
    container.innerHTML = html;
  }

  /* ── System info ── */

  function formatUptime(seconds) {
    if (!seconds) return null;
    var d = Math.floor(seconds / 86400);
    var h = Math.floor((seconds % 86400) / 3600);
    var m = Math.floor((seconds % 3600) / 60);
    var parts = [];
    if (d > 0) parts.push(d + 'д');
    if (h > 0) parts.push(h + 'ч');
    parts.push(m + 'м');
    return parts.join(' ');
  }

  function showSystemInfo() {
    fetch('/actuator/info')
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (info) {
        if (!info) return;
        var parts = [];
        if (info.build) parts.push('1C Exporter v' + info.build.version);
        if (info.app && info.app.springBootVersion) parts.push('Spring Boot ' + info.app.springBootVersion);
        if (info.java) parts.push('Java ' + info.java.version);
        if (info.process && info.process.uptime) parts.push('Uptime: ' + formatUptime(info.process.uptime));
        if (parts.length > 0) {
          document.getElementById('systemInfoText').textContent = parts.join(' · ');
          document.getElementById('systemInfo').style.display = '';
        }
      })
      .catch(function () { /* ignore */ });
  }

  /* ── Main update handler ── */

  function handleStatus(data) {
    updateKpi(data);
    renderExporters(data.exporters);
    renderAlerts(data);
  }

  /* ── REST initial fetch ── */

  fetch('/api/status', { headers: XHR_HEADERS })
    .then(function (r) {
      if (r.status === 401 || r.status === 403) {
        setChannelState('expired');
        return null;
      }
      return r.ok ? r.json() : null;
    })
    .then(function (data) { if (data) handleStatus(data); })
    .catch(function () { /* shown as empty */ });

  showSystemInfo();

  /* ── Status channel: WebSocket with REST polling fallback ── */

  /*
   * Три состояния канала статуса (GLOSSARY.md), различимые в UI:
   *   live    — статус приходит рассылкой /topic/status;
   *   polling — канал недоступен, статус опрашивается через /api/status;
   *   offline — не отвечает и REST: показаны последние полученные данные.
   *
   * Плюс expired — сеанс завершён. Состоянием канала это не является: сервер ответил,
   * и лечится оно входом, а не конфигурацией прокси. Без отдельной подписи 401 выглядел
   * бы как «Нет связи», то есть индикатор врал бы ровно там, где заведён не врать.
   *
   * До первого исхода подключения бейдж показывает «Подключение» — это не состояние,
   * а его отсутствие: рисовать «Опрос» было бы жёлтой вспышкой на каждой загрузке
   * страницы, «Реалтайм» — оптимистичной ложью там, где канал не поднимется.
   */
  var POLL_INTERVAL_MS = 3000;
  var RETRY_INTERVAL_MS = 30000;
  var SILENCE_TIMEOUT_MS = 8000;
  var OFFLINE_AFTER_FAILURES = 3;

  var CHANNEL_VIEW = {
    live: {
      text: 'Реалтайм',
      cls: 'badge-muted',
      title: 'Канал статуса открыт, обновление каждые 2 с.'
    },
    polling: {
      text: 'Опрос',
      cls: 'badge-warning',
      title: 'Канал статуса недоступен, статус опрашивается раз в 3 с.\n'
        + 'Возможные причины:\n'
        + '• обратный прокси не проксирует апгрейд WebSocket;\n'
        + '• публичный адрес не вписан в cors.allowed-origins;\n'
        + '• хендшейк пришёлся на окно старта приложения.\n'
        + 'Подключение повторяется каждые 30 с, перезагружать страницу не нужно.'
    },
    offline: {
      text: 'Нет связи',
      cls: 'badge-error',
      title: 'Сервер не ответил на три опроса /api/status подряд.\n'
        + 'На экране последние полученные данные — они могли устареть.'
    },
    expired: {
      text: 'Сеанс завершён',
      cls: 'badge-error',
      title: 'Сервер отвечает, но не признаёт сеанс: войдите заново,\n'
        + 'иначе данные на экране обновляться не будут.'
    }
  };

  var channelState = null;
  var pollTimer = null;
  var retryTimer = null;
  var silenceTimer = null;
  var pollFailures = 0;
  var pollEpoch = 0;
  var stompClient = null;
  var connecting = false;

  function setChannelState(next) {
    if (channelState === next) return;
    channelState = next;
    var view = CHANNEL_VIEW[next];
    var badge = document.getElementById('channelBadge');
    badge.className = 'badge channel-badge ' + view.cls;
    badge.title = view.title;
    document.getElementById('channelBadgeText').textContent = view.text;
  }

  /* ── Polling ── */

  /*
   * Ответ, вернувшийся после смены эпохи, игнорируется целиком. Иначе запоздалый успех
   * ставил бы «Опрос» поверх уже поднятого канала, а запоздалый отказ переносил бы
   * счётчик неудач в следующий эпизод — и «Нет связи» загоралось бы после двух отказов
   * вместо трёх.
   */
  function poll() {
    var epoch = pollEpoch;
    fetch('/api/status', { headers: XHR_HEADERS })
      .then(function (r) {
        if (epoch !== pollEpoch) return null;
        if (r.status === 401 || r.status === 403) {
          setChannelState('expired');
          return null;
        }
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.json();
      })
      .then(function (data) {
        if (data === null || epoch !== pollEpoch) return;
        pollFailures = 0;
        setChannelState('polling');
        handleStatus(data);
      })
      .catch(function () {
        if (epoch !== pollEpoch) return;
        // Одиночный сбой (рестарт прокси, потерянный пакет) не должен мигать красным:
        // мигающий индикатор оператор перестаёт читать.
        pollFailures++;
        if (pollFailures >= OFFLINE_AFTER_FAILURES) setChannelState('offline');
      });
  }

  function startPolling() {
    if (pollTimer) return;
    pollEpoch++;
    pollFailures = 0;
    setChannelState('polling');
    poll();
    pollTimer = setInterval(poll, POLL_INTERVAL_MS);
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer);
      pollTimer = null;
    }
    pollEpoch++;
    pollFailures = 0;
  }

  /* ── Silence watchdog ── */

  /*
   * Прокси или NAT роняет TCP по idle-таймауту, не посылая FIN: сокет остаётся полуоткрытым,
   * колбэк ошибки STOMP не срабатывает никогда, и дашборд показывал бы живой канал поверх
   * замороженных чисел. Рассылка идёт раз в 2 с и, пока сессия жива, гарантирована, поэтому
   * тишина дольше нескольких интервалов — надёжный признак того, что данные перестали идти.
   *
   * Сторож срабатывает и когда молчит не канал, а сам планировщик рассылки (пул
   * spring.task.scheduling.pool.size по умолчанию однопоточный и делится с другими
   * @Scheduled). Ложной тревогой это не является: данные действительно перестали приходить,
   * и уход на опрос их свежесть как раз возвращает — ценой лишнего переподключения.
   */
  function armSilenceWatchdog() {
    clearTimeout(silenceTimer);
    silenceTimer = setTimeout(dropChannel, SILENCE_TIMEOUT_MS);
  }

  function dropChannel() {
    clearTimeout(silenceTimer);
    if (stompClient) {
      try {
        stompClient.disconnect();
      } catch (e) {
        /* соединение уже мертво — состояние ниже выставляется в любом случае */
      }
      stompClient = null;
    }
    degrade();
  }

  /* ── Connect and retry ── */

  function degrade() {
    startPolling();
    scheduleRetry();
  }

  function scheduleRetry() {
    if (retryTimer) return;
    // Повтор молчаливый и без нарастающей паузы: отказ из-за окна старта транзиентный и
    // залечивается сам, отказ из-за прокси или Origin постоянный — там бейдж просто не гаснет.
    retryTimer = setInterval(connect, RETRY_INTERVAL_MS);
  }

  function stopRetry() {
    if (retryTimer) {
      clearInterval(retryTimer);
      retryTimer = null;
    }
  }

  function connect() {
    if (connecting || stompClient) return;
    connecting = true;

    var client;
    try {
      client = Stomp.over(new SockJS('/ws-status'));
    } catch (e) {
      connecting = false;
      degrade();
      return;
    }
    client.debug = null;

    client.connect({}, function () {
      connecting = false;
      stompClient = client;
      stopPolling();
      stopRetry();
      setChannelState('live');
      armSilenceWatchdog();
      client.subscribe('/topic/status', function (msg) {
        armSilenceWatchdog();
        setChannelState('live');
        handleStatus(JSON.parse(msg.body));
      });
    }, function () {
      // Колбэк зовётся и на неудачном подключении, и на разрыве живого канала.
      connecting = false;
      if (stompClient === client) stompClient = null;
      clearTimeout(silenceTimer);
      degrade();
    });
  }

  setInterval(refreshLastExportCells, 1000);
  document.addEventListener('visibilitychange', function () {
    if (!document.hidden) refreshLastExportCells();
  });

  connect();

})();
