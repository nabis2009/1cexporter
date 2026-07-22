/**
 * User profile page — load current user, update credentials.
 */
(function () {
  'use strict';

  var alertPlaceholder = document.getElementById('alertPlaceholder');
  var userSections = document.getElementById('userSections');

  /* ── Alerts (uses escapeHtml from utils.js) ── */

  function showAlert(type, message) {
    alertPlaceholder.innerHTML =
      '<div class="alert alert--' + type + '">' +
      '  <span class="alert__icon material-symbols-sharp">' +
           (type === 'success' ? 'check_circle' : 'error') + '</span>' +
      '  <span class="alert__text">' + escapeHtml(message) + '</span>' +
      '</div>';
  }

  /* ── Load current user ── */

  function loadCurrentUser() {
    fetch('/api/user')
      .then(function (r) {
        if (!r.ok) throw new Error('Failed to load user');
        return r.json();
      })
      .then(function (data) {
        document.getElementById('currentUsername').value = data.username;
        userSections.style.visibility = '';
      })
      .catch(function () {
        showAlert('error', 'Ошибка загрузки данных пользователя');
        userSections.style.visibility = '';
      });
  }

  /* ── Save ── */

  document.getElementById('btnSave').addEventListener('click', function () {
    alertPlaceholder.innerHTML = '';

    var currentPassword = document.getElementById('currentPassword').value;
    var newPassword = document.getElementById('newPassword').value;
    var confirmPassword = document.getElementById('confirmPassword').value;

    if (!currentPassword) {
      showAlert('error', 'Введите текущий пароль');
      return;
    }

    if (newPassword && newPassword !== confirmPassword) {
      showAlert('error', 'Пароли не совпадают');
      return;
    }

    if (newPassword && newPassword.length < 4) {
      showAlert('error', 'Минимальная длина пароля — 4 символа');
      return;
    }

    var body = {
      username: document.getElementById('username').value || null,
      currentPassword: currentPassword,
      newPassword: newPassword || null
    };

    fetch('/api/user', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    })
    .then(function (response) {
      return response.json().then(function (data) {
        return { ok: response.ok, data: data };
      });
    })
    .then(function (result) {
      if (!result.ok) {
        showAlert('error', result.data.error || 'Ошибка обновления');
        return;
      }
      showAlert('success', result.data.message);
      setTimeout(function () { window.location.href = '/'; }, 1500);
    })
    .catch(function () {
      showAlert('error', 'Ошибка сети');
    });
  });

  loadCurrentUser();

})();
