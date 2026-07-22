package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.security.UserCredentials;
import com.onec.log.server.security.UserCredentialsStore;
import com.onec.log.server.validation.UserValidation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/user")
public class UserController {

    private static final String AUDIT_ACTION_UPDATE_SELF = "UPDATE_SELF";
    private static final String RESPONSE_ERROR = "error";

    private final UserCredentialsStore credentialsStore;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogger auditLogger;

    public UserController(UserCredentialsStore credentialsStore,
                          PasswordEncoder passwordEncoder,
                          AuditLogger auditLogger) {
        this.credentialsStore = credentialsStore;
        this.passwordEncoder = passwordEncoder;
        this.auditLogger = auditLogger;
    }

    @GetMapping
    public ResponseEntity<Map<String, String>> getCurrentUser(Principal principal) {
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        var credentials = credentialsStore.findByUsername(principal.getName());
        var role = credentials.map(c -> c.effectiveRole().name()).orElse("USER");
        return ResponseEntity.ok(Map.of("username", principal.getName(), "role", role));
    }

    @PutMapping
    public ResponseEntity<Map<String, String>> updateUser(@RequestBody UpdateUserRequest request,
                                                          Principal principal,
                                                          HttpServletRequest httpRequest) {
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        String validationError = validateRequest(request);
        if (validationError != null) {
            return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, validationError));
        }

        var original = credentialsStore.findByUsername(principal.getName());
        if (original.isEmpty()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        UserCredentials updated;
        try {
            updated = credentialsStore.updateUser(principal.getName(),
                    (current, allUsers) -> applyUpdate(request, current, allUsers));
        } catch (InvalidCurrentPasswordException _) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ACTION_UPDATE_SELF,
                    principal.getName(), "Invalid current password");
            return ResponseEntity.badRequest().body(Map.of(RESPONSE_ERROR, "Неверный текущий пароль"));
        } catch (UsernameAlreadyExistsException _) {
            auditLogger.logFailure(principal, httpRequest, AUDIT_ACTION_UPDATE_SELF,
                    principal.getName(), "Username already exists");
            return ResponseEntity.badRequest()
                    .body(Map.of(RESPONSE_ERROR, "Пользователь с таким именем уже существует"));
        }

        if (original.get().equals(updated)) {
            return ResponseEntity.ok(Map.of("message", "Данные не изменены."));
        }

        auditLogger.logSuccess(principal, httpRequest, AUDIT_ACTION_UPDATE_SELF, principal.getName());

        HttpSession session = httpRequest.getSession(false);
        if (session != null) {
            session.invalidate();
        }

        return ResponseEntity.ok(Map.of("message", "Данные обновлены. Выполните повторный вход."));
    }

    private UserCredentials applyUpdate(UpdateUserRequest request,
                                          UserCredentials current,
                                          List<UserCredentials> allUsers) {
        if (!passwordEncoder.matches(request.currentPassword(), current.password())) {
            throw new InvalidCurrentPasswordException();
        }

        String newUsername = request.username() != null && !request.username().isBlank()
                ? request.username().trim()
                : current.username();

        if (!newUsername.equals(current.username())) {
            boolean taken = allUsers.stream()
                    .anyMatch(u -> u.username().equals(newUsername));
            if (taken) {
                throw new UsernameAlreadyExistsException();
            }
        }

        String newPasswordHash = request.newPassword() != null && !request.newPassword().isBlank()
                ? passwordEncoder.encode(request.newPassword())
                : current.password();

        return new UserCredentials(newUsername, newPasswordHash, current.role(), current.enabled());
    }

    private String validateRequest(UpdateUserRequest request) {
        if (request.currentPassword() == null || request.currentPassword().isBlank()) {
            return "Текущий пароль обязателен";
        }

        if (request.username() != null && !request.username().isBlank()) {
            String usernameError = UserValidation.validateUsername(request.username().trim());
            if (usernameError != null) {
                return usernameError;
            }
        }

        if (request.newPassword() != null && !request.newPassword().isBlank()) {
            String passwordError = UserValidation.validatePassword(request.newPassword());
            if (passwordError != null) {
                return passwordError;
            }
        }

        return null;
    }

    private static class InvalidCurrentPasswordException extends IllegalArgumentException {
    }

    private static class UsernameAlreadyExistsException extends IllegalArgumentException {
    }

    public record UpdateUserRequest(String username, String currentPassword, String newPassword) {}
}
