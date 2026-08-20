package com.onec.log.server.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "onec.log.security")
public class SecurityProperties {

    @NotBlank(message = "usersFile must not be blank")
    private String usersFile = "onec-log-server/users.json";

    @Valid
    private Lockout lockout = new Lockout();

    public String getUsersFile() {
        return usersFile;
    }

    public void setUsersFile(String usersFile) {
        this.usersFile = usersFile;
    }

    public Lockout getLockout() {
        return lockout;
    }

    public void setLockout(Lockout lockout) {
        this.lockout = lockout;
    }

    /**
     * Temporary lockout after repeated failed logins.
     *
     * <p>Keyed by user name rather than by client IP: the per-IP rate limiter is optional, off by
     * default, and trivially side-stepped by rotating the source address, whereas an online
     * password guess has to keep naming the same account.
     */
    public static class Lockout {

        private boolean enabled = true;

        /** Failures within {@link #window} before the account is locked. */
        @Positive(message = "maxAttempts must be positive")
        private int maxAttempts = 5;

        /** Sliding window the failures are counted in. */
        @NotNull(message = "window must not be null")
        private Duration window = Duration.ofMinutes(15);

        /** How long the account stays locked once the threshold is crossed. */
        @NotNull(message = "lockoutDuration must not be null")
        private Duration lockoutDuration = Duration.ofMinutes(15);

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public Duration getWindow() {
            return window;
        }

        public void setWindow(Duration window) {
            this.window = window;
        }

        public Duration getLockoutDuration() {
            return lockoutDuration;
        }

        public void setLockoutDuration(Duration lockoutDuration) {
            this.lockoutDuration = lockoutDuration;
        }
    }
}
