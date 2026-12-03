/**
 * Exporters page — fetch registered exporters, render cards, add/edit/stop/delete exporters.
 */
(function () {
  'use strict';

  var alertPlaceholder = document.getElementById('alertPlaceholder');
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
    NO_STORAGE: { css: 'badge-warning', label: 'Нет хранилища' },
    ERROR:      { css: 'badge-error',   label: 'Ошибка' },
    PAUSED:     { css: 'badge-warning', label: 'Пауза' },
    IDLE:       { css: 'badge-muted',   label: 'Ожидание' }
  };

  var typeLabel = {
    folder: 'Папка кластера',
    direct: 'Прямой путь'
  };

  var DIRECT_REFUSAL_MESSAGES = {
    ALREADY_RUNNING: 'Экспортер уже запущен',
    LOG_NOT_FOUND: 'Файл журнала регистрации (1Cv8.lgf) не найден по указанному пути',
    SUPPRESSED: 'Экспортер остановлен вручную — запустите его явно',
    RETRY_PAUSED: 'Экспортер ждёт паузу повторной попытки — запустите его явно, чтобы повторить сейчас',
    BINDING_CONFLICT: 'Эта база данных и хранилище уже заняты другим экспортером',
    EXECUTOR_UNAVAILABLE: 'Исполнитель экспортеров недоступен'
  };

  /* ── Failures ── */

  var FAILURE_NAMES_SHOWN = 5;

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

  /*
   * Отказы экспортёров регистрации, сгруппированные по тексту причины. У регистрации папки с
   * удалённым хранилищем отказывают все базы с одной и той же причиной: три десятка одинаковых строк
   * скрыли бы, что причина одна, а «первые N и ещё M» — что она одна у всех. Порядок групп — порядок первого
   * появления: сервер уже упорядочил отказы по имени базы.
   */
  function groupFailuresByReason(failures) {
    var groups = [];
    var byReason = Object.create(null);
    failures.forEach(function (failure) {
      var reason = failure.reason || '';
      var group = byReason[reason];
      if (!group) {
        group = { reason: reason, items: [] };
        byReason[reason] = group;
        groups.push(group);
      }
      group.items.push(failure);
    });
    return groups;
  }

  function renderFailureItem(exp, failure) {
    var label = escapeHtml(failure.databaseName || failure.key || '');
    var meta = formatFailureMeta(failure.since, failure.consecutiveFailures);
    var metaHtml = meta ? ' <span class="exp-failure__meta">(' + escapeHtml(meta) + ')</span>' : '';
    // Синхронный отказ запуска регистрации (#97) несёт в key id регистрации — отдельного экспортёра
    // за ним нет, и /api/exporters/start его не поднимет. Для реального ключа экспортёра кнопка
    // запускает повтор досрочно, не перезапуская остальные экспортёры регистрации (#111).
    var retryBtn = (failure.key && failure.key !== exp.id)
      ? '<button class="btn btn-outline btn-sm btn-start exp-failure__retry" data-key="' + escapeAttr(failure.key) +
        '" title="Повторить попытку сейчас">' +
        '  <span class="material-symbols-sharp" style="font-size:16px">play_arrow</span>' +
        '</button>'
      : '';
    return '<div class="exp-failure__item">' +
      '<span class="exp-failure__base">' + label + metaHtml + '</span>' +
      retryBtn +
      '</div>';
  }

  function renderFailures(exp) {
    if (exp.status !== 'ERROR') return '';
    var failures = exp.failures || [];

    // ERROR без отказов — несостоявшийся запуск регистрации (например, каталога папки не было):
    // экспортёров не завелось, отказывать было нечему, и причины у сервера нет — она в журнале.
    if (failures.length === 0) {
      return '<div class="alert alert--error exp-card-alert">' +
        '  <span class="alert__icon material-symbols-sharp">error</span>' +
        '  <span class="alert__text">Запуск регистрации не состоялся — причина в журнале сервера</span>' +
        '</div>';
    }

    return '<div class="alert alert--error exp-card-alert">' +
      '  <span class="alert__icon material-symbols-sharp">error</span>' +
      '  <div class="alert__text">' +
      groupFailuresByReason(failures).map(function (group) {
        var shown = group.items.slice(0, FAILURE_NAMES_SHOWN).map(function (item) {
          return renderFailureItem(exp, item);
        }).join('');
        var rest = group.items.slice(FAILURE_NAMES_SHOWN);
        var moreHtml = rest.length > 0
          ? '<details class="exp-failure__more"><summary>и ещё ' + rest.length + '</summary>' +
            rest.map(function (item) { return renderFailureItem(exp, item); }).join('') +
            '</details>'
          : '';
        return '<div class="exp-failure">' +
          '<div class="exp-failure__bases">' + shown + moreHtml + '</div>' +
          '<div class="exp-failure__reason font-mono">' + escapeHtml(group.reason) + '</div>' +
          '</div>';
      }).join('') +
      '  </div>' +
      '</div>';
  }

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
      renderFailures(exp) +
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

  /* ── Load & poll ── */

  /*
   * Страница перечитывает список сама. Иначе сразу после сохранения правки она показывала бы
   * «Активен»: PUT забывает отказ и поднимает новую сессию, которая к моменту ответа ещё не успела
   * упасть, — и так до ручного обновления, даже если правка не помогла.
   */
  var POLL_INTERVAL_MS = 5000;
  // Одна неудача опроса — не повод для плашки: сеть моргнула. О затяжной сообщает одна строка.
  var POLL_FAILURES_BEFORE_NOTICE = 3;

  var lastBody = null;
  var lastData = null;
  var lastSuccessAt = null;
  var consecutiveFailures = 0;
  var loadInFlight = false;
  var reloadPending = false;
  var pollTimer = null;

  function load() {
    // Запрос уже идёт — перечитать сразу после него: загрузка после сохранения не должна
    // потеряться за тиком опроса, который начался раньше неё.
    if (loadInFlight) {
      reloadPending = true;
      return;
    }
    loadInFlight = true;
    // X-Requested-With обязателен: без него сервер отвечает на истёкший сеанс 401 с вызовом Basic,
    // и браузер поверх страницы открывает собственное окно входа.
    fetch('/api/exporters', { headers: { 'X-Requested-With': 'XMLHttpRequest' } })
      .then(function (r) {
        // Сервер отвечает, но сеанс не признаёт — это не сбой связи, и ждать трёх неудач незачем:
        // данные не обновятся, пока не войти заново. Так же поступает дашборд.
        if (r.status === 401 || r.status === 403) {
          showPollNotice('expired');
          return null;
        }
        if (!r.ok) throw new Error('HTTP ' + r.status);
        return r.text();
      })
      .then(function (body) {
        if (body === null) return;
        var data = JSON.parse(body);
        consecutiveFailures = 0;
        lastSuccessAt = new Date();
        showPollNotice(null);
        // Тот же ответ — те же карточки: перерисовка раз в пять секунд сбрасывала бы hover и фокус.
        if (body !== lastBody) {
          lastBody = body;
          lastData = data;
          renderAll(data);
        }
      })
      .catch(function () {
        consecutiveFailures++;
        if (lastData === null) {
          document.getElementById('exporterCards').innerHTML =
            '<div class="alert alert--error"><span class="alert__icon material-symbols-sharp">error</span>' +
            '<span class="alert__text">Не удалось загрузить данные экспортеров</span></div>';
        } else if (consecutiveFailures >= POLL_FAILURES_BEFORE_NOTICE) {
          showPollNotice('offline');
        }
      })
      .finally(function () {
        loadInFlight = false;
        if (reloadPending) {
          reloadPending = false;
          load();
        }
      });
  }

  /*
   * Строка над карточками о том, почему данные могли устареть. Карта представлений, как CHANNEL_VIEW
   * на дашборде: состояние выбирает запись, а не ветвление в каждом месте, где она нужна.
   */
  var POLL_NOTICE_VIEW = {
    offline: {
      icon: 'sync_problem',
      text: 'Не удаётся обновить список экспортеров'
    },
    expired: {
      icon: 'lock',
      text: 'Сеанс завершён: войдите заново, иначе список не будет обновляться'
    }
  };

  /** state — ключ POLL_NOTICE_VIEW, или null, когда данные свежие и строки нет. */
  function showPollNotice(state) {
    var notice = document.getElementById('exportersPollNotice');
    if (!notice) return;
    var view = state ? POLL_NOTICE_VIEW[state] : null;
    if (!view) {
      notice.innerHTML = '';
      return;
    }
    var since = lastSuccessAt ? ' — данные на ' + lastSuccessAt.toLocaleTimeString('ru-RU') : '';
    notice.innerHTML =
      '<div class="alert alert--warning">' +
      '  <span class="alert__icon material-symbols-sharp">' + view.icon + '</span>' +
      '  <span class="alert__text">' + escapeHtml(view.text + since) + '</span>' +
      '</div>';
  }

  function startPolling() {
    stopPolling();
    pollTimer = setInterval(load, POLL_INTERVAL_MS);
  }

  function stopPolling() {
    if (pollTimer !== null) {
      clearInterval(pollTimer);
      pollTimer = null;
    }
  }

  // Скрытая вкладка не опрашивает: смотреть не на что, а запрос — это пересчёт снимка статуса.
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) {
      stopPolling();
    } else {
      load();
      startPolling();
    }
  });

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
        // Карточки могли отрисоваться раньше хранилищ — с идентификаторами вместо имён. Опрос их не
        // исправит: ответ не изменился, и перерисовки не будет.
        if (lastData !== null) renderAll(lastData);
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
          } else if (data.reason === 'DISABLED') {
            showAlert('success', 'Экспортер зарегистрирован (выключен)');
          } else {
            var reasonMsg = data.reason && DIRECT_REFUSAL_MESSAGES[data.reason];
            showAlert('error', reasonMsg || data.message || 'Экспортер не запущен');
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
  if (!document.hidden) startPolling();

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
        } else if (data.retryBroughtForward) {
          // Цикл жив и ждал паузу повторной попытки — нового не заводится, но повтор ускорен.
          // Не «работает»: экспортёр в отказе, пока не дошёл до работы (GLOSSARY.md).
          showAlert('success', 'Экспортер ждал паузу повторной попытки — попытка запущена досрочно');
        } else {
          showAlert('error', data.message || 'Экспортер не запущен');
        }
        load();
      })
      .catch(function (error) {
        showAlert('error', 'Ошибка запуска: ' + error.message);
      });
    },
    confirmDelete: function (id, name) {
      deleteTargetId = id;
      document.getElementById('deleteExporterName').textContent = name;
      Dialogs.open('deleteExporterDialog');
    }
  };
})();
