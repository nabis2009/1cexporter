/**
 * Storages page — load, render, add, delete storages.
 */
(function () {
  'use strict';

  var alertPlaceholder = document.getElementById('alertPlaceholder');
  var storageCards = document.getElementById('storageCards');
  var deleteTargetId = null;

  /* ── Helpers ── */

  function showAlert(type, message) {
    alertPlaceholder.innerHTML =
      '<div class="alert alert--' + type + '" style="margin-bottom:24px">' +
      '  <span class="alert__icon material-symbols-sharp">' +
           (type === 'success' ? 'check_circle' : 'error') + '</span>' +
      '  <span class="alert__text">' + escapeHtml(message) + '</span>' +
      '</div>';
  }

  /* ── Status badge ── */

  var statusMap = {
    CONNECTED: { css: 'badge-success', label: 'Подключен' },
    ERROR:     { css: 'badge-error',   label: 'Недоступен' },
    UNKNOWN:   { css: 'badge-muted',   label: 'Не проверен' }
  };

  /* ── Storage icon ── */

  var storageTypeMeta = {
    clickhouse:    { icon: 'database',    label: 'ClickHouse',            placeholder: 'jdbc:clickhouse://localhost:8123/default' },
    elasticsearch: { icon: 'search',      label: 'Elasticsearch',         placeholder: 'http://localhost:9200' },
    opensearch:    { icon: 'search',      label: 'OpenSearch',            placeholder: 'https://localhost:9200' },
    logstash:      { icon: 'output',      label: 'Logstash (TCP)',         placeholder: 'localhost:5044' },
    loki:          { icon: 'stream',      label: 'Grafana Loki',          placeholder: 'http://localhost:3100' },
    alloy:         { icon: 'stream',      label: 'Grafana Alloy (OTLP)',  placeholder: 'http://localhost:4318' },
    victorialogs:  { icon: 'monitoring',  label: 'VictoriaLogs',          placeholder: 'http://localhost:9428' },
    file:          { icon: 'description', label: 'Файл (JSON/CSV/LOG)',   placeholder: '/var/lib/1cexporter/export' }
  };

  function storageIcon(type) {
    return (storageTypeMeta[type] || storageTypeMeta.clickhouse).icon;
  }

  function storageTypeLabel(type) {
    return storageTypeMeta[type] ? storageTypeMeta[type].label : type;
  }

  function isSearchStorage(type) {
    return type === 'elasticsearch' || type === 'opensearch';
  }

  /* ── Type-specific card fields ── */

  var separationLabels = { H: 'По часам', D: 'По дням', M: 'По месяцам' };

  function renderTypeSpecificFields(s) {
    var html = '';
    var type = s.type;
    if (type === 'elasticsearch' || type === 'opensearch' || type === 'logstash') {
      if (s.separation) {
        html +=
          '<div class="stor-card-field">' +
          '  <span class="stor-card-field__label">Ротация индексов</span>' +
          '  <span class="stor-card-field__value">' + escapeHtml(separationLabels[s.separation] || s.separation) + '</span>' +
          '</div>';
      }
    }
    if (type === 'loki') {
      if (s.tenantId) {
        html +=
          '<div class="stor-card-field">' +
          '  <span class="stor-card-field__label">Tenant ID</span>' +
          '  <span class="stor-card-field__value">' + escapeHtml(s.tenantId) + '</span>' +
          '</div>';
      }
    }
    if (type === 'victorialogs') {
      if (s.accountId) {
        html +=
          '<div class="stor-card-field">' +
          '  <span class="stor-card-field__label">Account ID</span>' +
          '  <span class="stor-card-field__value">' + escapeHtml(s.accountId) + '</span>' +
          '</div>';
      }
      if (s.projectId) {
        html +=
          '<div class="stor-card-field">' +
          '  <span class="stor-card-field__label">Project ID</span>' +
          '  <span class="stor-card-field__value">' + escapeHtml(s.projectId) + '</span>' +
          '</div>';
      }
    }
    if (type === 'loki') {
      html +=
        '<div class="stor-card-field">' +
        '  <span class="stor-card-field__label">Фор��ат</span>' +
        '  <span class="stor-card-field__value">' + (s.protobufEnabled ? 'Protobuf + Snappy' : (s.gzipEnabled ? 'JSON + GZIP' : 'JSON')) + '</span>' +
        '</div>';
    }
    if (type === 'alloy' || type === 'victorialogs') {
      html +=
        '<div class="stor-card-field">' +
        '  <span class="stor-card-field__label">GZIP</span>' +
        '  <span class="stor-card-field__value">' + (s.gzipEnabled ? 'Включён' : 'Выключен') + '</span>' +
        '</div>';
    }
    if (type === 'file') {
      var formatLabels = { json: 'JSON', csv: 'CSV', log: 'LOG' };
      html +=
        '<div class="stor-card-field">' +
        '  <span class="stor-card-field__label">Формат</span>' +
        '  <span class="stor-card-field__value">' + escapeHtml(formatLabels[s.fileFormat] || s.fileFormat || 'json') + '</span>' +
        '</div>';
      if (s.maxFileSizeMb) {
        html +=
          '<div class="stor-card-field">' +
          '  <span class="stor-card-field__label">Макс. размер</span>' +
          '  <span class="stor-card-field__value">' + s.maxFileSizeMb + ' MB</span>' +
          '</div>';
      }
      html +=
        '<div class="stor-card-field">' +
        '  <span class="stor-card-field__label">Ротация</span>' +
        '  <span class="stor-card-field__value">' + (s.rotationEnabled !== false ? 'Включена' : 'Выключена') + '</span>' +
        '</div>';
    }
    return html;
  }

  /* ── Render card ── */

  function renderCard(s) {
    var badge = statusMap[s.status] || statusMap.UNKNOWN;
    var icon = storageIcon(s.type);

    var errorAlert = '';
    if (s.lastError) {
      errorAlert =
        '<div class="stor-card-alert">' +
        '  <div class="alert alert--error" style="margin-bottom:0">' +
        '    <span class="alert__icon material-symbols-sharp">error</span>' +
        '    <div>' +
        '      <div class="font-medium" style="margin-bottom:4px">Connection refused</div>' +
        '      <span class="alert__text">' + escapeHtml(s.lastError) + '</span>' +
        '    </div>' +
        '  </div>' +
        '</div>';
    }

    var testBtnLabel = isSearchStorage(s.type) ? 'Переподключить' : 'Проверить';

    return '<div class="card">' +
      '  <div class="stor-card-header">' +
      '    <div class="stor-card-header__left">' +
      '      <div class="stor-card-header__icon">' +
      '        <span class="material-symbols-sharp">' + icon + '</span>' +
      '      </div>' +
      '      <span class="stor-card-header__name">' + escapeHtml(s.name) + '</span>' +
      '      <span class="badge ' + badge.css + '">' + badge.label + '</span>' +
      '    </div>' +
      '    <div class="stor-card-header__actions">' +
      '      <button class="btn btn-outline btn-sm" data-action="test" data-id="' + escapeHtml(s.id) + '">' + testBtnLabel + '</button>' +
      '      <button class="btn btn-outline btn-sm" data-action="edit" data-id="' + escapeHtml(s.id) + '">Изменить</button>' +
      '      <button class="btn btn-outline btn-sm" data-action="delete" data-id="' + escapeHtml(s.id) + '" data-name="' + escapeHtml(s.name) + '">Удалить</button>' +
      '    </div>' +
      '  </div>' +
      '  <div class="stor-card-content">' +
      '    <div class="stor-card-field">' +
      '      <span class="stor-card-field__label">Название</span>' +
      '      <span class="stor-card-field__value">' + escapeHtml(s.name) + '</span>' +
      '    </div>' +
      '    <div class="stor-card-field">' +
      '      <span class="stor-card-field__label">Тип</span>' +
      '      <span class="stor-card-field__value">' + escapeHtml(storageTypeLabel(s.type)) + '</span>' +
      '    </div>' +
      (s.type === 'file'
        ? '    <div class="stor-card-field stor-card-field--wide">' +
          '      <span class="stor-card-field__label">Директория</span>' +
          '      <span class="stor-card-field__value font-mono">' + escapeHtml(s.outputDirectory || '—') + '</span>' +
          '    </div>'
        : '    <div class="stor-card-field stor-card-field--wide">' +
          '      <span class="stor-card-field__label">URL</span>' +
          '      <span class="stor-card-field__value font-mono">' + escapeHtml(s.url || '—') + '</span>' +
          '    </div>' +
          '    <div class="stor-card-field">' +
          '      <span class="stor-card-field__label">Пользователь</span>' +
          '      <span class="stor-card-field__value">' + escapeHtml(s.username || '—') + '</span>' +
          '    </div>' +
          '    <div class="stor-card-field">' +
          '      <span class="stor-card-field__label">Пароль</span>' +
          '      <span class="stor-card-field__value">••••••••</span>' +
          '    </div>') +
      renderTypeSpecificFields(s) +
      '  </div>' +
      errorAlert +
      '</div>';
  }

  /* ── Render all ── */

  function renderAll(storages) {
    if (!storages || storages.length === 0) {
      storageCards.innerHTML =
        '<div class="card storage-empty">' +
        '  <span class="material-symbols-sharp text-muted" style="font-size:48px;display:block;margin-bottom:16px">database</span>' +
        '  <span class="text-muted">Нет зарегистрированных хранилищ</span>' +
        '</div>';
      return;
    }
    storageCards.innerHTML = storages.map(renderCard).join('');
  }

  /* ── Load ── */

  function load() {
    fetch('/api/storages')
      .then(function (r) { return r.json(); })
      .then(function (data) { renderAll(data); })
      .catch(function () {
        storageCards.innerHTML =
          '<div class="alert alert--error"><span class="alert__icon material-symbols-sharp">error</span>' +
          '<span class="alert__text">Не удалось загрузить данные хранилищ</span></div>';
      });
  }

  /* ── Storage type change → update URL placeholder + show/hide type-specific fields ── */

  function updateTypeFields(type) {
    var meta = storageTypeMeta[type] || storageTypeMeta.clickhouse;
    document.getElementById('storageUrl').placeholder = meta.placeholder;

    var isFile = type === 'file';
    var isTcp = type === 'logstash';
    var hasIndex = type === 'elasticsearch' || type === 'opensearch' || type === 'logstash';
    var hasApiKey = type === 'elasticsearch' || type === 'opensearch';
    var hasAuth = !isFile && !isTcp;
    var isLoki = type === 'loki';
    var isAlloy = type === 'alloy';
    var isVictoriaLogs = type === 'victorialogs';

    document.getElementById('commonFields').style.display = isFile ? 'none' : '';
    document.getElementById('storageUser').closest('.form-group').style.display = hasAuth ? '' : 'none';
    document.getElementById('storagePassword').closest('.form-group').style.display = hasAuth ? '' : 'none';
    document.getElementById('fileFields').style.display = isFile ? '' : 'none';
    document.getElementById('indexFields').style.display = hasIndex ? '' : 'none';
    document.getElementById('storageApiKey').closest('.form-group').style.display = hasApiKey ? '' : 'none';
    document.getElementById('lokiFields').style.display = isLoki ? '' : 'none';
    document.getElementById('alloyFields').style.display = isAlloy ? '' : 'none';
    document.getElementById('victoriaLogsFields').style.display = isVictoriaLogs ? '' : 'none';
    document.querySelector('.ssl-section').style.display = isFile ? 'none' : '';
  }

  document.getElementById('storageType').addEventListener('change', function () {
    updateTypeFields(this.value);
  });

  /* ── Open "Add storage" dialog ── */

  var btnOpenAdd = document.getElementById('btnOpenAddDialog');
  if (btnOpenAdd) {
    btnOpenAdd.addEventListener('click', function () {
      resetAddForm();
      Dialogs.open('addStorageDialog');
    });
  }

  /* ── SSL toggle ── */

  document.getElementById('storageSsl').addEventListener('change', function () {
    document.getElementById('sslFields').style.display = this.checked ? '' : 'none';
    document.getElementById('storageSslStatus').textContent = this.checked ? 'Включён' : 'Выключен';
  });

  /* ── Collect form data ── */

  function collectFormData() {
    var type = document.getElementById('storageType').value;
    var formData = {
      type: type,
      name: document.getElementById('storageName').value.trim(),
      url: document.getElementById('storageUrl').value.trim(),
      username: document.getElementById('storageUser').value.trim(),
      password: document.getElementById('storagePassword').value,
      sslEnabled: document.getElementById('storageSsl').checked,
      certPath: document.getElementById('storageCert').value.trim(),
      keyPath: document.getElementById('storageKey').value.trim(),
      truststorePath: document.getElementById('storageTruststore').value.trim(),
      truststorePassword: document.getElementById('storageTruststorePassword').value
    };

    var editId = document.getElementById('storageId').value;
    if (editId) {
      formData.id = editId;
    }

    if (type === 'elasticsearch' || type === 'opensearch' || type === 'logstash') {
      formData.separation = document.getElementById('storageSeparation').value;
    }
    if (type === 'elasticsearch' || type === 'opensearch') {
      formData.apiKey = document.getElementById('storageApiKey').value;
    }
    if (type === 'loki') {
      formData.bearerToken = document.getElementById('lokiBearerToken').value;
      formData.tenantId = document.getElementById('lokiTenantId').value.trim();
      formData.gzipEnabled = document.getElementById('lokiGzip').checked;
      formData.protobufEnabled = document.getElementById('lokiProtobuf').checked;
    }
    if (type === 'alloy') {
      formData.bearerToken = document.getElementById('alloyBearerToken').value;
      formData.gzipEnabled = document.getElementById('alloyGzip').checked;
    }
    if (type === 'victorialogs') {
      formData.bearerToken = document.getElementById('vlBearerToken').value;
      formData.accountId = document.getElementById('vlAccountId').value.trim();
      formData.projectId = document.getElementById('vlProjectId').value.trim();
      formData.gzipEnabled = document.getElementById('vlGzip').checked;
    }
    if (type === 'file') {
      formData.outputDirectory = document.getElementById('fileOutputDir').value.trim();
      formData.fileFormat = document.getElementById('fileFormat').value;
      formData.maxFileSizeMb = parseInt(document.getElementById('fileMaxSize').value, 10) || 100;
      formData.rotationEnabled = document.getElementById('fileRotation').checked;
    }

    return formData;
  }

  /* ── Populate form for editing ── */

  function populateForm(s) {
    document.getElementById('storageId').value = s.id || '';
    document.getElementById('storageType').value = s.type || 'clickhouse';
    document.getElementById('storageName').value = s.name || '';
    document.getElementById('storageUrl').value = s.url || '';
    document.getElementById('storageUser').value = s.username || '';
    document.getElementById('storagePassword').value = '';
    document.getElementById('storageSsl').checked = !!s.sslEnabled;
    document.getElementById('sslFields').style.display = s.sslEnabled ? '' : 'none';
    document.getElementById('storageSslStatus').textContent = s.sslEnabled ? 'Включён' : 'Выключен';
    document.getElementById('storageCert').value = s.certPath || '';
    document.getElementById('storageKey').value = s.keyPath || '';
    document.getElementById('storageTruststore').value = s.truststorePath || '';
    document.getElementById('storageTruststorePassword').value = '';
    document.getElementById('storageSeparation').value = s.separation || 'H';
    document.getElementById('storageApiKey').value = '';
    document.getElementById('lokiBearerToken').value = '';
    document.getElementById('lokiTenantId').value = s.tenantId || '';
    document.getElementById('lokiGzip').checked = s.gzipEnabled !== false;
    document.getElementById('lokiProtobuf').checked = !!s.protobufEnabled;
    document.getElementById('alloyBearerToken').value = '';
    document.getElementById('alloyGzip').checked = s.gzipEnabled !== false;
    document.getElementById('vlBearerToken').value = '';
    document.getElementById('vlAccountId').value = s.accountId || '';
    document.getElementById('vlProjectId').value = s.projectId || '';
    document.getElementById('vlGzip').checked = s.gzipEnabled !== false;
    document.getElementById('fileOutputDir').value = s.outputDirectory || '';
    document.getElementById('fileFormat').value = s.fileFormat || 'json';
    document.getElementById('fileMaxSize').value = s.maxFileSizeMb || 100;
    document.getElementById('fileRotation').checked = s.rotationEnabled !== false;
    updateTypeFields(s.type || 'clickhouse');
  }

  /* ── Set dialog mode (add vs edit) ── */

  function setDialogMode(isEdit) {
    document.getElementById('addStorageDialogTitle').textContent =
      isEdit ? 'Изменить хранилище' : 'Добавить хранилище';
    document.getElementById('storageType').disabled = isEdit;
  }

  /* ── Save storage (add or edit) ── */

  document.getElementById('btnAddStorage').addEventListener('click', function () {
    alertPlaceholder.textContent = '';

    var formData = collectFormData();

    if (!formData.name) {
      showAlert('error', 'Заполните название хранилища');
      return;
    }
    if (formData.type === 'file') {
      if (!formData.outputDirectory) {
        showAlert('error', 'Укажите путь к директории для файлового экспорта');
        return;
      }
    } else if (!formData.url) {
      showAlert('error', 'Заполните URL хранилища');
      return;
    }

    var isEdit = !!formData.id;

    fetch('/api/storages', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(formData)
    })
    .then(function (response) {
      if (response.ok) {
        Dialogs.close('addStorageDialog');
        resetAddForm();
        showAlert('success', isEdit ? 'Хранилище обновлено' : 'Хранилище добавлено');
        load();
      } else {
        return response.json().then(function (err) {
          throw new Error(err.error || err.message || err.detail || JSON.stringify(err));
        });
      }
    })
    .catch(function (error) {
      showAlert('error', 'Ошибка сохранения: ' + error.message);
    });
  });

  function resetAddForm() {
    document.getElementById('storageId').value = '';
    document.getElementById('storageType').value = 'clickhouse';
    document.getElementById('storageName').value = '';
    document.getElementById('storageUrl').value = '';
    document.getElementById('storageUser').value = '';
    document.getElementById('storagePassword').value = '';
    document.getElementById('storageSsl').checked = false;
    document.getElementById('sslFields').style.display = 'none';
    document.getElementById('storageSslStatus').textContent = 'Выключен';
    document.getElementById('storageCert').value = '';
    document.getElementById('storageKey').value = '';
    document.getElementById('storageTruststore').value = '';
    document.getElementById('storageSeparation').value = 'H';
    document.getElementById('storageApiKey').value = '';
    document.getElementById('lokiBearerToken').value = '';
    document.getElementById('lokiTenantId').value = '';
    document.getElementById('lokiGzip').checked = true;
    document.getElementById('lokiProtobuf').checked = false;
    document.getElementById('alloyBearerToken').value = '';
    document.getElementById('alloyGzip').checked = true;
    document.getElementById('vlBearerToken').value = '';
    document.getElementById('vlAccountId').value = '';
    document.getElementById('vlProjectId').value = '';
    document.getElementById('vlGzip').checked = true;
    document.getElementById('fileOutputDir').value = '';
    document.getElementById('fileFormat').value = 'json';
    document.getElementById('fileMaxSize').value = '100';
    document.getElementById('fileRotation').checked = true;
    updateTypeFields('clickhouse');
    setDialogMode(false);
  }

  /* ── Delete storage ── */

  document.getElementById('btnConfirmDelete').addEventListener('click', function () {
    if (!deleteTargetId) return;
    alertPlaceholder.textContent = '';

    fetch('/api/storages/' + encodeURIComponent(deleteTargetId), { method: 'DELETE' })
      .then(function (response) {
        if (response.ok || response.status === 204) {
          Dialogs.close('deleteStorageDialog');
          showAlert('success', 'Хранилище удалено');
          load();
        } else {
          throw new Error('HTTP ' + response.status);
        }
      })
      .catch(function (error) {
        showAlert('error', 'Ошибка удаления: ' + error.message);
      });
  });

  load();

  /* ── Card action delegation ── */

  storageCards.addEventListener('click', function (e) {
    var btn = e.target.closest('[data-action]');
    if (!btn) return;
    var action = btn.getAttribute('data-action');
    var id = btn.getAttribute('data-id');
    if (action === 'test') {
      testStorage(id);
    } else if (action === 'edit') {
      editStorage(id);
    } else if (action === 'delete') {
      deleteTargetId = id;
      document.getElementById('deleteStorageName').textContent = btn.getAttribute('data-name');
      Dialogs.open('deleteStorageDialog');
    }
  });

  function testStorage(id) {
    alertPlaceholder.textContent = '';
    fetch('/api/storages/' + encodeURIComponent(id) + '/test', { method: 'POST' })
      .then(function (r) {
        if (!r.ok) {
          return r.json().catch(function () { return {}; }).then(function (err) {
            throw new Error(err.message || err.error || 'HTTP ' + r.status);
          });
        }
        return r.json();
      })
      .then(function (data) {
        if (data.status === 'CONNECTED') {
          showAlert('success', 'Подключение к «' + data.name + '» успешно');
        } else {
          showAlert('error', 'Не удалось подключиться: ' + (data.lastError || 'Неизвестная ошибка'));
        }
        load();
      })
      .catch(function (error) {
        showAlert('error', 'Не удалось выполнить проверку: ' + error.message);
      });
  }

  function editStorage(id) {
    fetch('/api/storages/' + encodeURIComponent(id))
      .then(function (r) {
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.json();
      })
      .then(function (data) {
        populateForm(data);
        setDialogMode(true);
        Dialogs.open('addStorageDialog');
      })
      .catch(function () {
        showAlert('error', 'Не удалось загрузить данные хранилища');
      });
  }
})();
