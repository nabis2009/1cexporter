/**
 * Dashboard — fetch status via REST + subscribe to WebSocket updates.
 */
(function () {
  'use strict';

  var currentSort = { field: null, asc: true };
  var filterText = '';
  var lastExporters = [];

  const statusBadge = {
    RUNNING: { css: 'badge-success', label: 'Активен' },
    WAITING: { css: 'badge-info',    label: 'Ожидание' },
    PAUSED:  { css: 'badge-warning', label: 'Пауза' },
    ERROR:   { css: 'badge-error',   label: 'Ошибка' },
    IDLE:    { css: 'badge-muted',   label: 'Завершён' }
  };

  function formatNumber(n) {
    return n != null ? n.toLocaleString('ru-RU') : '0';
  }

  function formatRate(n) {
    if (n == null || n === 0) return '0';
    if (n >= 10) return Math.round(n).toLocaleString('ru-RU');
    return n.toLocaleString('ru-RU', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
  }

  /* ── KPI cards ── */

  function updateKpi(data) {
    document.getElementById('kpiProcessed').textContent = formatNumber(data.processedEvents);
    document.getElementById('kpiSpeed').textContent = formatRate(data.eventsPerSecond) + ' / с';
    document.getElementById('kpiErrors').textContent = formatNumber(data.lostEvents);
    document.getElementById('kpiRunning').textContent = formatNumber(data.activeExporters);
    document.getElementById('kpiWaiting').textContent = formatNumber(data.waitingExporters);
    document.getElementById('kpiTotal').textContent = formatNumber(data.totalExporters);
  }

  /* ── Exporters table ── */

  var numericFields = { eventsPerSecond: true, queueFill: true };

  function sortExporters(exporters) {
    if (!currentSort.field) return exporters;
    var field = currentSort.field;
    var asc = currentSort.asc;
    var sorted = exporters.slice();
    sorted.sort(function (a, b) {
      var va = a[field], vb = b[field];
      if (va == null) va = numericFields[field] ? 0 : '';
      if (vb == null) vb = numericFields[field] ? 0 : '';
      var cmp;
      if (numericFields[field]) {
        cmp = va - vb;
      } else {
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
      var span6 = document.createElement('span');
      span6.className = 'exporter-last';
      span6.textContent = exp.lastExport || '';
      td6.appendChild(span6);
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
    container.innerHTML = '';
    if (data.lastError) {
      container.innerHTML =
        '<div class="alert alert--error">' +
        '  <span class="alert__icon material-symbols-sharp">error</span>' +
        '  <div>' +
        '    <div class="font-medium" style="margin-bottom:4px">Ошибка экспорта</div>' +
        '    <span class="alert__text">' + escapeHtml(data.lastError) + '</span>' +
        '  </div>' +
        '</div>';
    }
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

  fetch('/api/status')
    .then(function (r) { return r.json(); })
    .then(handleStatus)
    .catch(function () { /* shown as empty */ });

  showSystemInfo();

  /* ── WebSocket with REST polling fallback ── */

  var wsConnected = false;
  var pollTimer = null;

  function startPolling() {
    if (pollTimer) return;
    pollTimer = setInterval(function () {
      fetch('/api/status')
        .then(function (r) { return r.json(); })
        .then(handleStatus)
        .catch(function () { /* ignore */ });
    }, 3000);
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  try {
    var socket = new SockJS('/ws-status');
    var stompClient = Stomp.over(socket);
    stompClient.debug = null; // silence debug logs
    stompClient.connect({}, function () {
      wsConnected = true;
      stopPolling();
      stompClient.subscribe('/topic/status', function (msg) {
        handleStatus(JSON.parse(msg.body));
      });
    }, function () {
      wsConnected = false;
      startPolling();
    });
  } catch (e) {
    console.warn('WebSocket unavailable', e);
    startPolling();
  }

})();
