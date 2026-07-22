package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.security.UserCredentials;
import com.onec.log.server.security.UserCredentialsStore;
import com.onec.log.server.security.UserRole;
import com.onec.log.server.validation.UserValidation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private static final String RESPONSE_ERROR = "error";
    private static final String RESPONSE_MESSAGE = "message";
    private static final String AUDIT_CREATE_USER = "CREATE_USER";
    private static final String AUDIT_UPDATE_USER = "UPDATE_USER";
    private static final String AUDIT_DELETE_USER = "DELETE_USER";

    private final UserCredentialsStore credentialsStore;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogger auditLogger;

    public AdminUserController(UserCredentialsStore credentialsStore,
                               PasswordEncoder passwordEncoder,
                               AuditLogger auditLogger) {
        this.credentialsStore = credentialsStore;
        this.passwordEncoder = passwordEncoder;
        this.auditLogger = auditLogger;
    }

    @GetMapping
    public ResponseEntity<List<UserResponse>> listUsers() {
        var users = credentialsStore.loadAll().stream()
                .map(u -> new UserResponse(u.username(), u.effectiveRole(), u.isEnabled()))
                .toList();
        return ResponseEntity.ok(users);
    }

    @PostMapping
    public ResponseEntity<Map<String, String>> createUser(@RequestBody CreateUserRequest request,
                                                          Principal principal,
                                                          HttpServletRequest httpRequest) {
        var error = validateCreateRequest(request);
        if (error != null) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_CREATE_USER,
                    request.username(), error);
            return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, error));
        }

        var role = request.role() != null ? request.role() : UserRole.USER;
        var credentials = new UserCredentials(
                request.username().trim(),
                passwordEncoder.encode(request.password()),
                role,
                true
        );

        try {
            credentialsStore.addUser(credentials);
        } catch (IllegalArgumentException e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_CREATE_USER,
                    credentials.username(), e.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of(RESPONSE_ERROR, e.getMessage()));
        }

        auditLogger.logSuccess(principal, httpRequest, AUDIT_CREATE_USER, credentials.username());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of(RESPONSE_MESSAGE, "Пользователь создан: " + credentials.username()));
    }

    @PutMapping("/{username}")
    public ResponseEntity<Map<String, String>> updateUser(@PathVariable("username") String username,
                                                          @RequestBody UpdateUserRequest request,
                                                          Principal principal,
                                                          HttpServletRequest httpRequest) {
        var validationResponse = validateUsernameAndPassword(username, request.password(),
                AUDIT_UPDATE_USER, principal, httpRequest);
        if (validationResponse != null) {
            return validationResponse;
        }

        try {
            credentialsStore.updateUser(username,
                    (current, allUsers) -> applyUserUpdate(request, current, username, allUsers));
        } catch (IllegalArgumentException e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_UPDATE_USER, username, e.getMessage());
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of(RESPONSE_ERROR, e.getMessage()));
        } catch (LastAdminProtectionException e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_UPDATE_USER, username, e.getMessage());
            return ResponseEntity.badRequest()
                    .body(Map.of(RESPONSE_ERROR, e.getMessage()));
        }

        auditLogger.logSuccess(principal, httpRequest, AUDIT_UPDATE_USER, username);
        return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Пользователь обновлён: " + username));
    }

    @DeleteMapping("/{username}")
    public ResponseEntity<Map<String, String>> deleteUser(@PathVariable("username") String username,
                                                          Principal principal,
                                                          HttpServletRequest httpRequest) {
        var usernameError = UserValidation.validateUsername(username);
        if (usernameError != null) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_USER, username, usernameError);
            return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, usernameError));
        }

        if (principal != null && principal.getName().equals(username)) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_USER, username,
                    "Self-deletion attempted");
            return ResponseEntity.badRequest()
                    .body(Map.of(RESPONSE_ERROR, "Невозможно удалить собственную учётную запись"));
        }

        try {
            credentialsStore.removeUser(username, users -> {
                var target = users.stream()
                        .filter(u -> u.username().equals(username))
                        .findFirst()
                        .orElse(null);
                if (target == null) {
                    return true;
                }
                if (target.effectiveRole() == UserRole.ADMIN && isLastAdmin(username, users)) {
                    throw new LastAdminProtectionException("Невозможно удалить последнего администратора");
                }
                return true;
            });
        } catch (LastAdminProtectionException e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_USER, username, e.getMessage());
            return ResponseEntity.badRequest()
                    .body(Map.of(RESPONSE_ERROR, e.getMessage()));
        } catch (IllegalArgumentException e) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_DELETE_USER, username, e.getMessage());
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of(RESPONSE_ERROR, e.getMessage()));
        }

        auditLogger.logSuccess(principal, httpRequest, AUDIT_DELETE_USER, username);
        return ResponseEntity.ok(Map.of(RESPONSE_MESSAGE, "Пользователь удалён: " + username));
    }

    private ResponseEntity<Map<String, String>> validateUsernameAndPassword(
            String username, String password, String action,
            Principal principal, HttpServletRequest httpRequest) {
        var usernameError = UserValidation.validateUsername(username);
        if (usernameError != null) {
            auditLogger.logFailure(principal, httpRequest, action, username, usernameError);
            return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, usernameError));
        }

        if (password != null && !password.isBlank()) {
            String passwordError = UserValidation.validatePassword(password);
            if (passwordError != null) {
                auditLogger.logFailure(principal, httpRequest, action, username, passwordError);
                return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, passwordError));
            }
        }
        return null;
    }

    private UserCredentials applyUserUpdate(UpdateUserRequest request,
                                            UserCredentials current, String username,
                                            List<UserCredentials> allUsers) {
        var newRole = request.role() != null ? request.role() : current.role();
        var newEnabled = request.enabled() != null ? request.enabled() : current.enabled();

        if (current.effectiveRole() == UserRole.ADMIN) {
            boolean demoting = newRole != null && newRole != UserRole.ADMIN;
            boolean disabling = newEnabled != null && !newEnabled;
            if ((demoting || disabling) && isLastAdmin(username, allUsers)) {
                throw new LastAdminProtectionException(demoting
                        ? "Невозможно понизить роль последнего администратора"
                        : "Невозможно отключить последнего администратора");
            }
        }

        var newPassword = request.password() != null && !request.password().isBlank()
                ? passwordEncoder.encode(request.password())
                : current.password();
        return new UserCredentials(current.username(), newPassword, newRole, newEnabled);
    }

    private boolean isLastAdmin(String username, List<UserCredentials> users) {
        var admins = users.stream()
                .filter(u -> u.effectiveRole() == UserRole.ADMIN && u.isEnabled())
                .toList();
        return admins.size() == 1 && admins.getFirst().username().equals(username);
    }

    private String validateCreateRequest(CreateUserRequest request) {
        String usernameError = UserValidation.validateUsername(
                request.username() != null ? request.username().trim() : null);
        if (usernameError != null) {
            return usernameError;
        }
        return UserValidation.validatePassword(request.password());
    }

    static class LastAdminProtectionException extends IllegalStateException {
        LastAdminProtectionException(String message) {
            super(message);
        }
    }

    public record UserResponse(String username, UserRole role, boolean enabled) {}
    public record CreateUserRequest(String username, String password, UserRole role) {}
    public record UpdateUserRequest(UserRole role, Boolean enabled, String password) {}
}
