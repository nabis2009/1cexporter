package com.onec.log.server.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JsonFileUserDetailsServiceTest {

    private final UserCredentialsStore credentialsStore = mock(UserCredentialsStore.class);
    private final LoginAttemptService loginAttemptService = mock(LoginAttemptService.class);
    private final JsonFileUserDetailsService service =
            new JsonFileUserDetailsService(credentialsStore, loginAttemptService);

    @Test
    void accountIsNonLockedWhenServiceReportsNoLock() {
        when(credentialsStore.findByUsername("admin")).thenReturn(Optional.of(
                new UserCredentials("admin", "hash", UserRole.ADMIN, true)));
        when(loginAttemptService.isLocked("admin")).thenReturn(false);

        assertThat(service.loadUserByUsername("admin").isAccountNonLocked()).isTrue();
    }

    /**
     * Флаг проверяется {@code DaoAuthenticationProvider} до сверки пароля — именно поэтому
     * заблокированный аккаунт не тратит BCrypt-cost и кеш успешных сверок его не обходит.
     */
    @Test
    void accountIsLockedWhenServiceReportsLock() {
        when(credentialsStore.findByUsername("admin")).thenReturn(Optional.of(
                new UserCredentials("admin", "hash", UserRole.ADMIN, true)));
        when(loginAttemptService.isLocked("admin")).thenReturn(true);

        assertThat(service.loadUserByUsername("admin").isAccountNonLocked()).isFalse();
    }

    @Test
    void unknownUserStillThrows() {
        when(credentialsStore.findByUsername("ghost")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.loadUserByUsername("ghost"))
                .isInstanceOf(UsernameNotFoundException.class);
    }
}
