/**
 * Settings page — load config, manage CLST folders, save.
 */
(function () {
  'use strict';

  var alertPlaceholder = document.getElementById('alertPlaceholder');

  /* ── Alerts ── */

  function showAlert(type, message) {
    alertPlaceholder.innerHTML =
      '<div class="alert alert--' + type + '">' +
      '  <span class="alert__icon material-symbols-sharp">' +
           (type === 'success' ? 'check_circle' : 'error') + '</span>' +
      '  <span class="alert__text">' + escapeHtml(message) + '</span>' +
      '</div>';
  }

  /* ── Switch status text ── */

  document.getElementById('enabled').addEventListener('change', function () {
    document.getElementById('enabledStatus').textContent = this.checked ? 'Включён' : 'Выключен';
  });

  document.getElementById('loadArchive').addEventListener('change', function () {
    document.getElementById('loadArchiveStatus').textContent = this.checked ? 'Включён' : 'Выключен';
  });

  document.getElementById('logFileEnabled').addEventListener('change', function () {
    document.getElementById('logFileEnabledStatus').textContent = this.checked ? 'Включён' : 'Выключен';
    document.getElementById('logFileSettings').classList.toggle('log-file-settings--visible', this.checked);
  });

  /* ── Load config ── */

  var settingsSections = document.getElementById('settingsSections');

  function loadConfig() {
    fetch('/api/config')
      .then(function (r) { return r.json(); })
      .then(function (data) {
        if (data.portion != null) document.getElementById('portion').value = data.portion;
        if (data.writingMaxDop != null) document.getElementById('writingMaxDop').value = data.writingMaxDop;
        if (data.collectedFactor != null) document.getElementById('collectedFactor').value = data.collectedFactor;
        if (data.readingTimeout != null) document.getElementById('readingTimeout').value = data.readingTimeout;
        if (data.maxConcurrentExporters != null) document.getElementById('maxConcurrentExporters').value = data.maxConcurrentExporters;
        if (data.idlePauseMs != null) document.getElementById('idlePauseMs').value = data.idlePauseMs;
        if (data.enabled != null) {
          document.getElementById('enabled').checked = data.enabled;
          document.getElementById('enabledStatus').textContent = data.enabled ? 'Включён' : 'Выключен';
        }
        if (data.loadArchive != null) {
          document.getElementById('loadArchive').checked = data.loadArchive;
          document.getElementById('loadArchiveStatus').textContent = data.loadArchive ? 'Включён' : 'Выключен';
        }
        if (data.logFileEnabled != null) {
          document.getElementById('logFileEnabled').checked = data.logFileEnabled;
          document.getElementById('logFileEnabledStatus').textContent = data.logFileEnabled ? 'Включён' : 'Выключен';
          document.getElementById('logFileSettings').classList.toggle('log-file-settings--visible', data.logFileEnabled);
        }
        if (data.logPath != null) document.getElementById('logPath').value = data.logPath;
        if (data.logRetentionDays != null) document.getElementById('logRetention').value = data.logRetentionDays;
        if (data.logMaxFileSizeMb != null) document.getElementById('logMaxFileSize').value = data.logMaxFileSizeMb;
        if (data.spillDirectory != null) document.getElementById('spillDirectory').value = data.spillDirectory;
        if (data.spillMaxSizeMb != null) document.getElementById('spillMaxSizeMb').value = data.spillMaxSizeMb;
        if (data.spillReplayIntervalSeconds != null) document.getElementById('spillReplayInterval').value = data.spillReplayIntervalSeconds;
        if (data.logLevels) {
          document.querySelectorAll('.log-level-select').forEach(function (select) {
            var logger = select.getAttribute('data-logger');
            if (data.logLevels[logger]) {
              select.value = data.logLevels[logger];
            }
          });
        }
        settingsSections.style.visibility = '';
      })
      .catch(function () {
        settingsSections.style.visibility = '';
      });
  }

  /* ── Save config ── */

  document.querySelectorAll('.btn-save').forEach(function (btn) {
    btn.addEventListener('click', saveConfig);
  });

  function saveConfig() {
    alertPlaceholder.innerHTML = '';

    var logLevels = {};
    document.querySelectorAll('.log-level-select').forEach(function (select) {
      logLevels[select.getAttribute('data-logger')] = select.value;
    });

    var formData = {
      enabled: document.getElementById('enabled').checked,
      portion: parseInt(document.getElementById('portion').value) || 1000,
      writingMaxDop: parseInt(document.getElementById('writingMaxDop').value) || 1,
      collectedFactor: parseInt(document.getElementById('collectedFactor').value) || 2,
      readingTimeout: parseInt(document.getElementById('readingTimeout').value) || 5,
      maxConcurrentExporters: parseInt(document.getElementById('maxConcurrentExporters').value) || 3,
      idlePauseMs: parseInt(document.getElementById('idlePauseMs').value) || 500,
      spillMaxSizeMb: parseInt(document.getElementById('spillMaxSizeMb').value) || 1024,
      loadArchive: document.getElementById('loadArchive').checked,
      logFileEnabled: document.getElementById('logFileEnabled').checked,
      logPath: document.getElementById('logPath').value,
      logRetentionDays: parseInt(document.getElementById('logRetention').value) || 30,
      logMaxFileSizeMb: parseInt(document.getElementById('logMaxFileSize').value) || 100,
      logLevels: logLevels
    };

    fetch('/api/config', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(formData)
    })
    .then(function (response) {
      if (response.ok) {
        showAlert('success', 'Конфигурация сохранена');
      } else {
        return response.json().then(function (err) {
          throw new Error(err.error || err.message || err.detail || JSON.stringify(err));
        });
      }
    })
    .catch(function (error) {
      showAlert('error', 'Ошибка сохранения: ' + error.message);
    });
  }

  loadConfig();

})();
