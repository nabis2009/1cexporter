package com.onec.log.server.security;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Service
public class JsonFileUserDetailsService implements UserDetailsService {

    private final UserCredentialsStore credentialsStore;
    private final LoginAttemptService loginAttemptService;

    public JsonFileUserDetailsService(UserCredentialsStore credentialsStore,
                                      LoginAttemptService loginAttemptService) {
        this.credentialsStore = Objects.requireNonNull(credentialsStore, "credentialsStore must not be null");
        this.loginAttemptService = Objects.requireNonNull(loginAttemptService,
                "loginAttemptService must not be null");
    }

    /**
     * {@inheritDoc}
     *
     * <p>The {@code accountNonLocked} flag is what enforces the lockout. It is checked by
     * {@code DaoAuthenticationProvider} in {@code preAuthenticationChecks}, i.e. <em>before</em>
     * the password is compared, so a locked account costs no BCrypt work — which is both the point
     * (guessing stops being cheap for the attacker and expensive for us) and the reason a locked
     * account answers measurably faster. That timing difference is the accepted residual side
     * channel, documented on {@link LoginAttemptService}.
     *
     * <p>Because the check runs before the comparison, the positive-result cache in
     * {@code CachingPasswordEncoder} cannot be used to slip past a lock.
     */
    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        var credentials = credentialsStore.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));

        return new User(
                credentials.username(),
                credentials.password(),
                credentials.isEnabled(),
                true,
                true,
                !loginAttemptService.isLocked(username),
                List.of(new SimpleGrantedAuthority("ROLE_" + credentials.effectiveRole().name()))
        );
    }
}
