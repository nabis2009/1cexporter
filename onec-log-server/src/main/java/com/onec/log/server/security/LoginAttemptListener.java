package com.onec.log.server.security;

import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.WebAuthenticationDetails;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Feeds {@link LoginAttemptService} from Spring Security's authentication events.
 *
 * <p>Listening to {@link AbstractAuthenticationFailureEvent} rather than only to the
 * bad-credentials subtype keeps the counter honest for every rejection path (disabled account,
 * locked account, provider errors). Unknown user names are counted as well: with
 * {@code hideUserNotFoundExceptions} at its default, a missing user is reported as bad
 * credentials anyway, and the response code is identical either way — so counting them leaks
 * nothing while keeping the code branch-free.
 *
 * <p>The events are published by {@code DefaultAuthenticationEventPublisher}, contributed by
 * Boot's {@code SecurityAutoConfiguration}. That this actually happens with the application's own
 * {@code SecurityFilterChain} and {@code UserDetailsService} in place is what
 * {@code LoginLockoutIntegrationTest} verifies — the mechanism is silent when it does not.
 */
@Component
public class LoginAttemptListener {

    private final LoginAttemptService loginAttemptService;

    public LoginAttemptListener(LoginAttemptService loginAttemptService) {
        this.loginAttemptService = Objects.requireNonNull(loginAttemptService,
                "loginAttemptService must not be null");
    }

    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        Authentication authentication = event.getAuthentication();
        loginAttemptService.recordFailure(authentication.getName(), remoteAddress(authentication));
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        loginAttemptService.recordSuccess(event.getAuthentication().getName());
    }

    private static String remoteAddress(Authentication authentication) {
        return authentication.getDetails() instanceof WebAuthenticationDetails details
                ? details.getRemoteAddress()
                : null;
    }
}
