/**
 * Health Check page — load /actuator/health, /actuator/info, /actuator/prometheus.
 */
(function () {
  'use strict';

  /* ── Status alert ── */

  function renderStatusAlert(status, total, unavailable) {
    var el = document.getElementById('statusAlert');
    if (status === 'UP') {
      el.innerHTML =
        '<div class="alert alert--success" style="margin-bottom:24px">' +
        '  <span class="alert__icon material-symbols-sharp">check_circle</span>' +
        '  <div>' +
        '    <div class="font-medium" style="margin-bottom:4px">Статус системы: Работоспособна</div>' +
        '    <span class="alert__text">Все ' + total + ' компонентов работают нормально.</span>' +
        '  </div>' +
        '</div>';
    } else {
      el.innerHTML =
        '<div class="alert alert--warning" style="margin-bottom:24px">' +
        '  <span class="alert__icon material-symbols-sharp">warning</span>' +
        '  <div>' +
        '    <div class="font-medium" style="margin-bottom:4px">Статус системы: Частично работоспособна</div>' +
        '    <span class="alert__text">' + unavailable + ' из ' + total + ' компонентов недоступны. Отдельные компоненты работают штатно.</span>' +
        '  </div>' +
        '</div>';
    }
  }

  /* ── Application info ── */

  function renderAppInfo(info) {
    document.getElementById('appRuntime').textContent = info.runtime || '—';
    document.getElementById('appJvm').textContent = info.jvm || '—';
    document.getElementById('appSpringBoot').textContent = info.springBoot || '—';
    document.getElementById('appUptime').textContent = info.uptime || '—';
    document.getElementById('appMemory').textContent = info.memory || '—';
  }

  /* ── Exporter health table ── */

  var statusBadge = {
    UP:        { css: 'badge-success', label: 'UP' },
    OK:        { css: 'badge-success', label: 'UP' },
    CONNECTED: { css: 'badge-success', label: 'UP' },
    DOWN:      { css: 'badge-error',   label: 'DOWN' },
    ERROR:     { css: 'badge-error',   label: 'DOWN' },
    UNKNOWN:   { css: 'badge-muted',   label: 'UNKNOWN' }
  };

  function extractHost(url) {
    if (!url) return '—';
    try {
      var clean = url.replace(/^jdbc:[a-z0-9]+:\/\//i, 'http://');
      var parsed = new URL(clean);
      return parsed.host || '—';
    } catch (_) {
      return url;
    }
  }

  function capitalizeType(type) {
    var names = {
      clickhouse: 'ClickHouse', elasticsearch: 'Elasticsearch',
      opensearch: 'OpenSearch', logstash: 'Logstash',
      loki: 'Loki', alloy: 'Alloy', victorialogs: 'VictoriaLogs', file: 'File'
    };
    return names[(type || '').toLowerCase()] || type || '—';
  }

  function renderExporters(exporters) {
    var tbody = document.getElementById('exporterHealthBody');
    if (!exporters || exporters.length === 0) {
      tbody.innerHTML =
        '<tr><td colspan="5" style="padding:32px;text-align:center">' +
        '<span class="text-muted">Нет зарегистрированных хранилищ</span></td></tr>';
      return;
    }
    tbody.innerHTML = exporters.map(function (e) {
      var badge = statusBadge[e.status] || statusBadge.UNKNOWN;
      return '<tr>' +
        '<td>' + escapeHtml(e.storage) + '</td>' +
        '<td>' + escapeHtml(e.type) + '</td>' +
        '<td><span class="badge ' + badge.css + '">' + badge.label + '</span></td>' +
        '<td class="font-mono">' + escapeHtml(e.host) + '</td>' +
        '<td>' + escapeHtml(e.ping || '—') + '</td>' +
        '</tr>';
    }).join('');
  }

  /* ── Prometheus metrics ── */

  function renderMetrics(m) {
    document.getElementById('metricEventsTotal').textContent = m.eventsTotal || '—';
    document.getElementById('metricEventsPerSec').textContent = m.eventsPerSec || '—';
    document.getElementById('metricErrorsTotal').textContent = m.errorsTotal || '—';
    document.getElementById('metricHeapUsed').textContent = m.heapUsed || '—';
  }

  /* ── Format bytes ── */

  function formatBytes(bytes) {
    if (!bytes || bytes <= 0) return '—';
    var units = ['B', 'KB', 'MB', 'GB'];
    var i = 0;
    var val = bytes;
    while (val >= 1024 && i < units.length - 1) { val /= 1024; i++; }
    return val.toFixed(i > 0 ? 1 : 0) + ' ' + units[i];
  }

  /* ── Format uptime ── */

  function formatUptime(seconds) {
    if (!seconds) return '—';
    var d = Math.floor(seconds / 86400);
    var h = Math.floor((seconds % 86400) / 3600);
    var m = Math.floor((seconds % 3600) / 60);
    var parts = [];
    if (d > 0) parts.push(d + 'д');
    if (h > 0) parts.push(h + 'ч');
    parts.push(m + 'м');
    return parts.join(' ');
  }

  /* ── Load health data ── */

  function loadHealth() {
    fetch('/actuator/health')
      .then(function (r) { return r.json(); })
      .then(function (data) {
        var status = data.status || 'UNKNOWN';
        var components = data.components || {};
        var keys = Object.keys(components);
        var total = keys.length;
        var down = keys.filter(function (k) { return components[k].status === 'DOWN'; }).length;

        renderStatusAlert(status, total, down);
        document.getElementById('appStatusBadge').textContent = status;
        document.getElementById('appStatusBadge').className =
          'badge ' + (status === 'UP' ? 'badge-success' : 'badge-error');
      })
      .catch(function () {
        renderStatusAlert('DOWN', 0, 0);
      });
  }

  function loadStorages() {
    fetch('/api/storages')
      .then(function (r) { return r.json(); })
      .then(function (storages) {
        if (!storages || storages.length === 0) {
          renderExporters([]);
          return;
        }
        var exporters = storages.map(function (s) {
          return {
            id: s.id,
            storage: s.name || s.id,
            type: capitalizeType(s.type),
            status: s.status || 'UNKNOWN',
            host: extractHost(s.url),
            ping: s.lastResponse != null ? s.lastResponse + ' ms' : '—'
          };
        });
        renderExporters(exporters);
        testAllStorages(storages, exporters);
      })
      .catch(function () {
        renderExporters([]);
      });
  }

  function testAllStorages(storages, exporters) {
    storages.forEach(function (s, i) {
      fetch('/api/storages/' + encodeURIComponent(s.id) + '/test', { method: 'POST' })
        .then(function (r) { return r.json(); })
        .then(function (result) {
          exporters[i].status = result.status || 'UNKNOWN';
          exporters[i].ping = result.lastResponse != null ? result.lastResponse + ' ms' : '—';
          renderExporters(exporters);
        })
        .catch(function () {});
    });
  }

  function loadInfo() {
    fetch('/actuator/info')
      .then(function (r) { return r.json(); })
      .then(function (data) {
        var java = data.java || {};
        var app = data.app || {};
        renderAppInfo({
          runtime: (java.runtime && java.runtime.name ? java.runtime.name + ' ' + java.runtime.version : '—'),
          jvm: java.jvm ? java.jvm.name + ' ' + java.jvm.version : '—',
          springBoot: app.springBootVersion || '—',
          uptime: formatUptime(data.process && data.process.uptime),
          memory: formatBytes(data.process && data.process.memory && data.process.memory.heap)
        });
      })
      .catch(function () {
        renderAppInfo({});
      });
  }

  function loadMetrics() {
    var metrics = {};
    var fetches = [
      fetch('/actuator/metrics/onec.log.events.exported')
        .then(function (r) { return r.json(); })
        .then(function (d) {
          var val = d.measurements && d.measurements[0] ? d.measurements[0].value : 0;
          metrics.eventsTotal = Number(val).toLocaleString('ru-RU');
        })
        .catch(function () { metrics.eventsTotal = '—'; }),
      fetch('/api/status')
        .then(function (r) { return r.json(); })
        .then(function (d) {
          metrics.eventsPerSec = d.eventsPerSecond != null ? String(Math.round(d.eventsPerSecond)) : '0';
        })
        .catch(function () { metrics.eventsPerSec = '—'; }),
      fetch('/actuator/metrics/onec.log.events.lost')
        .then(function (r) { return r.json(); })
        .then(function (d) {
          var val = d.measurements && d.measurements[0] ? d.measurements[0].value : 0;
          metrics.errorsTotal = Number(val).toLocaleString('ru-RU');
        })
        .catch(function () { metrics.errorsTotal = '—'; }),
      fetch('/actuator/metrics/jvm.memory.used')
        .then(function (r) { return r.json(); })
        .then(function (d) {
          var val = d.measurements && d.measurements[0] ? d.measurements[0].value : 0;
          metrics.heapUsed = formatBytes(val);
        })
        .catch(function () { metrics.heapUsed = '—'; })
    ];

    Promise.all(fetches).then(function () {
      renderMetrics(metrics);
    });
  }

  function loadAll() {
    loadHealth();
    loadStorages();
    loadInfo();
    loadMetrics();
  }

  document.getElementById('btnRefresh').addEventListener('click', loadAll);

  loadAll();
})();
