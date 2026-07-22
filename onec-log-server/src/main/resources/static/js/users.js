document.addEventListener('DOMContentLoaded', () => {
    loadUsers();

    document.getElementById('btnAddUser').addEventListener('click', handleAddUser);
    document.getElementById('btnEditUser').addEventListener('click', handleEditUser);
    document.getElementById('btnDeleteUser').addEventListener('click', handleDeleteUser);

    document.getElementById('usersTableBody').addEventListener('click', (e) => {
        const btn = e.target.closest('[data-action]');
        if (!btn) return;
        const action = btn.dataset.action;
        if (action === 'edit') {
            openEditDialog(btn.dataset.username, btn.dataset.role, btn.dataset.enabled === 'true');
        } else if (action === 'delete') {
            openDeleteDialog(btn.dataset.username);
        }
    });
});

async function loadUsers() {
    try {
        const res = await fetch('/api/admin/users');
        if (!res.ok) throw new Error('Failed to load users');
        const users = await res.json();
        renderUsers(users);
    } catch (e) {
        showAlert('Ошибка загрузки пользователей', 'error');
    }
}

function renderUsers(users) {
    const tbody = document.getElementById('usersTableBody');
    if (users.length === 0) {
        tbody.innerHTML = '<tr><td colspan="4" class="text-muted" style="text-align:center;padding:40px">Нет пользователей</td></tr>';
        return;
    }

    tbody.innerHTML = users.map(function(u) {
        const roleLabel = u.role === 'ADMIN' ? 'Администратор' : 'Пользователь';
        const roleBadge = u.role === 'ADMIN' ? 'badge-info' : 'badge-muted';
        const statusLabel = u.enabled ? 'Активен' : 'Отключён';
        const statusBadge = u.enabled ? 'badge-success' : 'badge-error';

        return '<tr>' +
            '<td><span class="font-mono">' + escapeHtml(u.username) + '</span></td>' +
            '<td><span class="badge ' + roleBadge + '">' + roleLabel + '</span></td>' +
            '<td><span class="badge ' + statusBadge + '">' + statusLabel + '</span></td>' +
            '<td style="text-align:right">' +
                '<button class="btn btn-ghost btn-sm btn-icon" title="Редактировать" data-action="edit" data-username="' + escapeHtml(u.username) + '" data-role="' + escapeHtml(u.role) + '" data-enabled="' + u.enabled + '">' +
                    '<span class="material-symbols-sharp">edit</span>' +
                '</button>' +
                '<button class="btn btn-ghost btn-sm btn-icon" title="Удалить" data-action="delete" data-username="' + escapeHtml(u.username) + '">' +
                    '<span class="material-symbols-sharp">delete</span>' +
                '</button>' +
            '</td>' +
            '</tr>';
    }).join('');
}

async function handleAddUser() {
    const username = document.getElementById('newUsername').value.trim();
    const password = document.getElementById('newPassword').value;
    const role = document.getElementById('newRole').value;

    if (!username || !password) {
        showAlert('Заполните все обязательные поля', 'error');
        return;
    }
    if (password.length < 4) {
        showAlert('Минимальная длина пароля — 4 символа', 'error');
        return;
    }

    try {
        const res = await fetch('/api/admin/users', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ username: username, password: password, role: role })
        });
        const data = await res.json();
        if (!res.ok) {
            showAlert(data.error || 'Ошибка создания', 'error');
            return;
        }
        Dialogs.close('addUserDialog');
        document.getElementById('addUserForm').reset();
        showAlert(data.message, 'success');
        loadUsers();
    } catch (e) {
        showAlert('Ошибка сети', 'error');
    }
}

function openEditDialog(username, role, enabled) {
    document.getElementById('editUsername').value = username;
    document.getElementById('editUsernameDisplay').value = username;
    document.getElementById('editRole').value = role;
    document.getElementById('editEnabled').value = String(enabled);
    document.getElementById('editPassword').value = '';
    Dialogs.open('editUserDialog');
}

async function handleEditUser() {
    const username = document.getElementById('editUsername').value;
    const role = document.getElementById('editRole').value;
    const enabled = document.getElementById('editEnabled').value === 'true';
    const password = document.getElementById('editPassword').value;

    const body = { role, enabled };
    if (password) {
        if (password.length < 4) {
            showAlert('Минимальная длина пароля — 4 символа', 'error');
            return;
        }
        body.password = password;
    }

    try {
        const res = await fetch('/api/admin/users/' + encodeURIComponent(username), {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        const data = await res.json();
        if (!res.ok) {
            showAlert(data.error || 'Ошибка обновления', 'error');
            return;
        }
        Dialogs.close('editUserDialog');
        showAlert(data.message, 'success');
        loadUsers();
    } catch (e) {
        showAlert('Ошибка сети', 'error');
    }
}

function openDeleteDialog(username) {
    document.getElementById('deleteUsername').value = username;
    document.getElementById('deleteUsernameTxt').textContent = username;
    Dialogs.open('deleteUserDialog');
}

async function handleDeleteUser() {
    const username = document.getElementById('deleteUsername').value;

    try {
        const res = await fetch('/api/admin/users/' + encodeURIComponent(username), {
            method: 'DELETE'
        });
        const data = await res.json();
        if (!res.ok) {
            showAlert(data.error || 'Ошибка удаления', 'error');
            return;
        }
        Dialogs.close('deleteUserDialog');
        showAlert(data.message, 'success');
        loadUsers();
    } catch (e) {
        showAlert('Ошибка сети', 'error');
    }
}

function showAlert(message, type) {
    const placeholder = document.getElementById('alertPlaceholder');
    const alertClass = type === 'error' ? 'alert--error' : 'alert--success';
    placeholder.innerHTML =
        '<div class="alert ' + alertClass + '">' +
        '<span class="material-symbols-sharp">' + (type === 'error' ? 'error' : 'check_circle') + '</span>' +
        '<span>' + escapeHtml(message) + '</span>' +
        '</div>';
}
