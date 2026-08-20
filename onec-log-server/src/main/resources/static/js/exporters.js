/**
 * Exporters page — fetch registered exporters, render cards, add/edit/stop/delete exporters.
 */
(function () {
  'use strict';

  var alertPlaceholder = document.getElementById('alertPlaceholder');
  var stopTargetKey = null;
  var deleteTargetId = null;
  var storagesList = [];

  /* ── Helpers ── */

  function showAlert(type, message) {
    alertPlaceholder.innerHTML =
      '<div class="alert alert--' + type + '" style="margin-bottom:24px">' +
      '  <span class="alert__icon material-symbols-sharp">' +
           (type === 'success' ? 'check_circle' : 'error') + '</span>' +
      '  <span class="alert__text">' + escapeHtml(message) + '</span>' +
      '</div>';
  }

  var statusBadge = {
    RUNNING:    { css: 'badge-success', label: 'Активен' },
    REGISTERED: { css: 'badge-muted',   label: 'Зарегистрирован' },
    DISABLED:   { css: 'badge-muted',   label: 'Выключен' },
    ERROR:      { css: 'badge-error',   label: 'Ошибка' },
    PAUSED:     { css: 'badge-warning', label: 'Пауза' },
    IDLE:       { css: 'badge-muted',   label: 'Ожидание' }
  };

  var typeLabel = {
    folder: 'Папка кластера',
    direct: 'Прямой путь'
  };

  function renderCard(exp) {
    var badge = statusBadge[exp.status] || statusBadge.IDLE;
    var safeId = escapeHtml(exp.id || '');
    var safeName = escapeHtml(exp.name || exp.folder || '');

    var detailField = '';
    if (exp.type === 'folder') {
      detailField =
        '<div class="exp-card-field exp-card-field--wide">' +
        '  <span class="exp-card-field__label">Папка кластера</span>' +
        '  <span class="exp-card-field__value font-mono">' + escapeHtml(exp.folder || '—') + '</span>' +
        '</div>' +
        '<div class="exp-card-field">' +
        '  <span class="exp-card-field__label">Маска</span>' +
        '  <span class="exp-card-field__value font-mono">' + escapeHtml(exp.mask || '.*') + '</span>' +
        '</div>' +
        '<div class="exp-card-field">' +
        '  <span class="exp-card-field__label">Шаблон</span>' +
        '  <span class="exp-card-field__value">' + escapeHtml(exp.template || '[IBNAME]') + '</span>' +
        '</div>';
    } else {
      detailField =
        '<div class="exp-card-field exp-card-field--wide">' +
        '  <span class="exp-card-field__label">Путь к инфобазе</span>' +
        '  <span class="exp-card-field__value font-mono">' + escapeHtml(exp.path || '—') + '</span>' +
        '</div>' +
        '<div class="exp-card-field">' +
        '  <span class="exp-card-field__label">База данных</span>' +
        '  <span class="exp-card-field__value">' + escapeHtml(exp.name || '—') + '</span>' +
        '</div>';
    }

    var storageIds = exp.storageIds || (exp.storageId ? [exp.storageId] : []);
    var storageName = storageIds.map(getStorageName).join(', ') || '—';
    detailField +=
      '<div class="exp-card-field">' +
      '  <span class="exp-card-field__label">Хранилище</span>' +
      '  <span class="exp-card-field__value">' + escapeHtml(storageName) + '</span>' +
      '</div>';

    // Остановленные ключи рисуются на уровне ключа, а не регистрации: /stop гасит одну инфобазу,
    // а folder-регистрация покрывает много, и статус регистрации такую разницу не выражает.
    var suppressed = exp.suppressedKeys || [];
    if (suppressed.length > 0) {
      detailField +=
        '<div class="exp-card-field exp-card-field--wide">' +
        '  <span class="exp-card-field__label">Остановлены вручную</span>' +
        '  <span class="exp-card-field__value">' +
        suppressed.map(function (key) {
          return '<span class="badge badge-warning font-mono" style="margin-right:6px">' + escapeHtml(key) + '</span>' +
            '<button class="btn btn-outline btn-sm btn-start" data-key="' + escapeAttr(key) + '" title="Запустить">' +
            '  <span class="material-symbols-sharp" style="font-size:16px">play_arrow</span>' +
            '</button>';
        }).join(' ') +
        '  </span>' +
        '</div>';
    }

    return '<div class="card">' +
      '  <div class="exp-card-header">' +
      '    <div class="exp-card-header__left">' +
      '      <span class="exp-card-header__name">' + safeName + '</span>' +
      '      <span class="badge ' + badge.css + '">' + badge.label + '</span>' +
      '      <span class="badge badge-muted" style="margin-left:4px">' + escapeHtml(typeLabel[exp.type] || exp.type) + '</span>' +
      '    </div>' +
      '    <div class="exp-card-header__actions">' +
      '      <button class="btn btn-outline btn-sm btn-edit" data-id="' + escapeAttr(exp.id || '') + '" title="Редактировать">' +
      '        <span class="material-symbols-sharp" style="font-size:16px">edit</span>' +
      '      </button>' +
      '      <button class="btn btn-outline btn-sm btn-delete" data-id="' + escapeAttr(exp.id || '') + '" data-name="' + escapeAttr(exp.name || exp.folder || '') + '" title="Удалить">' +
      '        <span class="material-symbols-sharp" style="font-size:16px">delete</span>' +
      '      </button>' +
      '    </div>' +
      '  </div>' +
      '  <div class="exp-card-content">' + detailField + '</div>' +
      '</div>';
  }

  function renderAll(exporters) {
    var container = document.getElementById('exporterCards');
    if (!exporters || exporters.length === 0) {
      container.innerHTML =
        '<div class="card" style="padding:48px;text-align:center">' +
        '  <span class="text-muted">Нет зарегистрированных экспортеров</span>' +
        '</div>';
      return;
    }
    container.innerHTML = exporters.map(renderCard).join('');
  }

  /* ── Event delegation for card buttons ── */

  document.getElementById('exporterCards').addEventListener('click', function (e) {
    var editBtn = e.target.closest('.btn-edit');
    if (editBtn) {
      Exporters.edit(editBtn.dataset.id);
      return;
    }
    var deleteBtn = e.target.closest('.btn-delete');
    if (deleteBtn) {
      Exporters.confirmDelete(deleteBtn.dataset.id, deleteBtn.dataset.name);
      return;
    }
    var startBtn = e.target.closest('.btn-start');
    if (startBtn) {
      Exporters.start(startBtn.dataset.key);
    }
  });

  function load() {
    fetch('/api/exporters')
      .then(function (r) { return r.json(); })
      .then(function (data) { renderAll(data); })
      .catch(function () {
        document.getElementById('exporterCards').innerHTML =
          '<div class="alert alert--error"><span class="alert__icon material-symbols-sharp">error</span>' +
          '<span class="alert__text">Не удалось загрузить данные экспортеров</span></div>';
      });
  }

  /* ── Default enabled from global config ── */

  var defaultExporterEnabled = false;

  function loadDefaultEnabled() {
    fetch('/api/config/export-enabled')
      .then(function (r) { return r.json(); })
      .then(function (data) {
        defaultExporterEnabled = !!data.enabled;
        var checkbox = document.getElementById('exporterEnabled');
        if (checkbox) checkbox.checked = defaultExporterEnabled;
      })
      .catch(function () { defaultExporterEnabled = false; });
  }

  loadDefaultEnabled();

  /* ── Load storages for selectors ── */

  function loadStorages() {
    fetch('/api/storages')
      .then(function (r) { return r.json(); })
      .then(function (data) {
        storagesList = data || [];
        populateStorageSelect('exporterStorage', '');
        populateStorageSelect('editStorage', '');
      })
      .catch(function () { storagesList = []; });
  }

  function populateStorageSelect(selectId, selectedId) {
    var select = document.getElementById(selectId);
    if (!select) return;
    select.textContent = '';
    var placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = '— Выберите хранилище —';
    select.appendChild(placeholder);
    storagesList.forEach(function (s) {
      var opt = document.createElement('option');
      opt.value = s.id;
      opt.textContent = s.name + ' (' + s.type + ')';
      if (s.id === selectedId) opt.selected = true;
      select.appendChild(opt);
    });
  }

  function getStorageName(storageId) {
    for (var i = 0; i < storagesList.length; i++) {
      if (storagesList[i].id === storageId) return storagesList[i].name;
    }
    return storageId || '—';
  }

  loadStorages();

  /* ── Mode toggle ── */

  var modeSelect = document.getElementById('exporterMode');
  if (modeSelect) {
    modeSelect.addEventListener('change', function () {
      var isFolder = this.value === 'folder';
      document.getElementById('folderFields').style.display = isFolder ? '' : 'none';
      document.getElementById('directFields').style.display = isFolder ? 'none' : '';
      document.getElementById('exporterModeHint').textContent = isFolder
        ? 'Инфобазы будут обнаружены автоматически из файла 1CV8Clst.lst. Новые инфобазы будут подхвачены при появлении.'
        : 'Укажите полный путь к директории инфобазы и имя базы данных для экспорта.';
    });
  }

  /* ── Add exporter ── */

  var btnAdd = document.getElementById('btnAddExporter');
  if (btnAdd) {
    btnAdd.addEventListener('click', function () {
      alertPlaceholder.innerHTML = '';
      var mode = document.getElementById('exporterMode').value;
      var storageId = document.getElementById('exporterStorage').value;
      if (!storageId) {
        showAlert('error', 'Выберите хранилище');
        return;
      }

      if (mode === 'folder') {
        var folder = document.getElementById('clstFolder').value.trim();
        if (!folder) {
          showAlert('error', 'Укажите путь к папке кластера');
          return;
        }
        var body = {
          folder: folder,
          mask: document.getElementById('clstMask').value.trim() || null,
          template: document.getElementById('clstTemplate').value.trim() || null,
          storageIds: [storageId],
          enabled: document.getElementById('exporterEnabled').checked
        };
        fetch('/api/exporters/folders', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(body)
        })
        .then(handleResponse)
        .then(function (data) {
          Dialogs.close('addExporterDialog');
          resetAddForm();
          showAlert('success', 'Папка кластера добавлена. Запущено экспортеров: ' + (data.exportersStarted || 0));
          load();
        })
        .catch(handleError);
      } else {
        var path = document.getElementById('directPath').value.trim();
        var name = document.getElementById('directName').value.trim();
        if (!path || !name) {
          showAlert('error', 'Заполните путь и название базы данных');
          return;
        }
        fetch('/api/exporters/direct', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ path: path, name: name, storageIds: [storageId], enabled: document.getElementById('exporterEnabled').checked })
        })
        .then(handleResponse)
        .then(function (data) {
          Dialogs.close('addExporterDialog');
          resetAddForm();
          if (data.started) {
            showAlert('success', 'Экспортер запущен');
          } else {
            showAlert('error', data.message || 'Экспортер уже запущен или лог не найден');
          }
          load();
        })
        .catch(handleError);
      }
    });
  }

  /* ── Edit exporter ── */

  function openEditDialog(id) {
    fetch('/api/exporters/' + encodeURIComponent(id))
      .then(handleResponse)
      .then(function (exp) {
        document.getElementById('editId').value = exp.id;
        document.getElementById('editType').value = exp.type;

        document.getElementById('editEnabled').checked = exp.enabled !== false;
        var firstStorageId = (exp.storageIds && exp.storageIds.length > 0) ? exp.storageIds[0] : (exp.storageId || '');
        populateStorageSelect('editStorage', firstStorageId);

        if (exp.type === 'folder') {
          document.getElementById('editFolderFields').style.display = '';
          document.getElementById('editDirectFields').style.display = 'none';
          document.getElementById('editFolder').value = exp.folder || '';
          document.getElementById('editMask').value = exp.mask || '';
          document.getElementById('editTemplate').value = exp.template || '';
        } else {
          document.getElementById('editFolderFields').style.display = 'none';
          document.getElementById('editDirectFields').style.display = '';
          document.getElementById('editPath').value = exp.path || '';
          document.getElementById('editName').value = exp.name || '';
        }

        Dialogs.open('editExporterDialog');
      })
      .catch(handleError);
  }

  var btnSave = document.getElementById('btnSaveExporter');
  if (btnSave) {
    btnSave.addEventListener('click', function () {
      alertPlaceholder.innerHTML = '';
      var id = document.getElementById('editId').value;
      var type = document.getElementById('editType').value;

      var editStorageId = document.getElementById('editStorage').value;
      if (!editStorageId) {
        showAlert('error', 'Выберите хранилище');
        return;
      }
      var body = { type: type, storageIds: [editStorageId], enabled: document.getElementById('editEnabled').checked };

      if (type === 'folder') {
        body.folder = document.getElementById('editFolder').value.trim();
        body.mask = document.getElementById('editMask').value.trim() || null;
        body.template = document.getElementById('editTemplate').value.trim() || null;
        if (!body.folder) {
          showAlert('error', 'Укажите путь к папке кластера');
          return;
        }
      } else {
        body.path = document.getElementById('editPath').value.trim();
        body.name = document.getElementById('editName').value.trim();
        if (!body.path || !body.name) {
          showAlert('error', 'Заполните путь и название базы данных');
          return;
        }
      }

      fetch('/api/exporters/' + encodeURIComponent(id), {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      })
      .then(handleResponse)
      .then(function () {
        Dialogs.close('editExporterDialog');
        showAlert('success', 'Экспортер обновлён');
        load();
      })
      .catch(handleError);
    });
  }

  /* ── Delete exporter ── */

  var btnDelete = document.getElementById('btnConfirmDelete');
  if (btnDelete) {
    btnDelete.addEventListener('click', function () {
      if (!deleteTargetId) return;
      alertPlaceholder.innerHTML = '';

      fetch('/api/exporters/' + encodeURIComponent(deleteTargetId), {
        method: 'DELETE'
      })
      .then(function (response) {
        if (response.ok) return {};
        return response.json().then(function (err) {
          throw new Error(err.error || err.message || err.detail || JSON.stringify(err));
        });
      })
      .then(function () {
        Dialogs.close('deleteExporterDialog');
        showAlert('success', 'Экспортер удалён');
        load();
      })
      .catch(function (error) {
        showAlert('error', 'Ошибка удаления: ' + error.message);
      });
    });
  }

  /* ── Stop exporter ── */

  var btnStop = document.getElementById('btnConfirmStop');
  if (btnStop) {
    btnStop.addEventListener('click', function () {
      if (!stopTargetKey) return;
      alertPlaceholder.innerHTML = '';

      fetch('/api/exporters/stop', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ key: stopTargetKey })
      })
      .then(handleResponse)
      .then(function (data) {
        Dialogs.close('stopExporterDialog');
        if (data.stopped) {
          showAlert('success', 'Экспортер остановлен');
        } else {
          showAlert('error', data.message || 'Экспортер не найден');
        }
        load();
      })
      .catch(function (error) {
        showAlert('error', 'Ошибка остановки: ' + error.message);
      });
    });
  }

  function handleResponse(response) {
    if (response.ok) return response.json();
    return response.json().then(function (err) {
      throw new Error(err.error || err.message || err.detail || JSON.stringify(err));
    });
  }

  function handleError(error) {
    showAlert('error', 'Ошибка: ' + error.message);
  }

  function resetAddForm() {
    document.getElementById('exporterMode').value = 'folder';
    document.getElementById('clstFolder').value = '';
    document.getElementById('clstMask').value = '';
    document.getElementById('clstTemplate').value = '';
    document.getElementById('directPath').value = '';
    document.getElementById('directName').value = '';
    document.getElementById('exporterEnabled').checked = defaultExporterEnabled;
    populateStorageSelect('exporterStorage', '');
    document.getElementById('folderFields').style.display = '';
    document.getElementById('directFields').style.display = 'none';
    document.getElementById('exporterModeHint').textContent =
      'Инфобазы будут обнаружены автоматически из файла 1CV8Clst.lst. Новые инфобазы будут подхвачены при появлении.';
  }

  load();

  /* ── Public API (for button handlers) ── */

  window.Exporters = {
    edit: function (id) {
      openEditDialog(id);
    },
    start: function (key) {
      alertPlaceholder.innerHTML = '';
      fetch('/api/exporters/start', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ key: key })
      })
      .then(handleResponse)
      .then(function (data) {
        if (data.started) {
          showAlert('success', 'Экспортер запущен');
        } else {
          showAlert('error', data.message || 'Экспортер не запущен');
        }
        load();
      })
      .catch(function (error) {
        showAlert('error', 'Ошибка запуска: ' + error.message);
      });
    },
    confirmStop: function (key, name) {
      stopTargetKey = key;
      document.getElementById('stopExporterName').textContent = name;
      Dialogs.open('stopExporterDialog');
    },
    confirmDelete: function (id, name) {
      deleteTargetId = id;
      document.getElementById('deleteExporterName').textContent = name;
      Dialogs.open('deleteExporterDialog');
    }
  };
})();
