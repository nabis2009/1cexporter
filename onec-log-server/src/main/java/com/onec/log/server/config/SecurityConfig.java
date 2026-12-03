package com.onec.log.server.config;

import com.onec.log.server.filter.OriginValidationFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import com.onec.log.server.service.StorageConnectionTester;
import com.onec.log.server.util.ClientIpResolver;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.RequestCacheConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.beans.factory.BeanCreationException;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    private static final String ROLE_ADMIN = "ADMIN";

    @Bean
    PasswordEncoder passwordEncoder() {
        return new CachingPasswordEncoder(new BCryptPasswordEncoder(12));
    }

    @Bean
    ClientIpResolver clientIpResolver(OnecLogProperties properties) {
        var server = properties.getServer();
        return new ClientIpResolver(server.isTrustForwardedHeaders(),
                server.getTrustedProxies(),
                server.getMaxForwardedHops());
    }

    @Bean
    StorageConnectionTester storageConnectionTester(OnecLogProperties properties) {
        return new StorageConnectionTester(properties.getServer().getTestConnectionTimeoutSec());
    }

    /**
     * Authorization for the Actuator endpoints.
     *
     * <p>Runs ahead of the application chain and matches through {@link EndpointRequest} rather
     * than string paths, so the rules follow the endpoints wherever they are served — including
     * a separate {@code management.server.port}, where the child context reuses this very filter
     * chain from its parent.
     *
     * <p><strong>Session policy is {@code NEVER}, not {@code STATELESS}.</strong> {@code STATELESS}
     * swaps the {@code SecurityContextRepository} for a request-scoped one, so a browser request
     * carrying a session cookie arrives anonymous — which would blank out the Health page and the
     * dashboard version, both of which read {@code /actuator/info} and {@code /actuator/metrics}
     * with nothing but the session. {@code NEVER} reads an existing session and creates none.
     *
     * <p><strong>The request cache is disabled for the same class of reason.</strong>
     * {@code NEVER} only governs the context repository; {@code ExceptionTranslationFilter} still
     * calls {@code requestCache.saveRequest(...)} before the entry point, and the default
     * {@code HttpSessionRequestCache} creates a session to do it. An operator who forgets
     * {@code basic_auth} in Prometheus would otherwise mint one session per scrape.
     *
     * <p><strong>The entry point answers 401 without a challenge.</strong> {@code httpBasic}
     * would otherwise send {@code WWW-Authenticate: Basic}, and the browser would raise its native
     * credentials dialog over the UI once a session expires. Machine clients are unaffected:
     * {@code curl -u} and Prometheus {@code basic_auth} send the header preemptively. Note that
     * {@code BasicAuthenticationFilter} keeps its own entry point for a <em>wrong</em> password —
     * the plain 401 applies to anonymous requests, which is the UI case.
     */
    @Bean
    @Order(1)
    SecurityFilterChain actuatorSecurityFilterChain(HttpSecurity http) {
        try {
            http
                .securityMatcher(EndpointRequest.toAnyEndpoint())
                .authorizeHttpRequests(requests -> requests
                    // Probes carry no credentials: Dockerfile HEALTHCHECK, compose and the smoke
                    // test all poll health anonymously. Details stay gated by show-details.
                    .requestMatchers(EndpointRequest.to("health")).permitAll()
                    .requestMatchers(EndpointRequest.to("prometheus")).hasRole(ROLE_ADMIN)
                    .anyRequest().authenticated()
                )
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session
                    .sessionCreationPolicy(SessionCreationPolicy.NEVER))
                .requestCache(RequestCacheConfigurer::disable)
                .exceptionHandling(exceptions -> exceptions
                    .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .httpBasic(Customizer.withDefaults());

            return http.build();
        } catch (Exception e) {
            throw new BeanCreationException("Error configuring actuator SecurityFilterChain", e);
        }
    }

    /**
     * Снимает автоматическую регистрацию {@link OriginValidationFilter} в общей сервлет-цепочке.
     *
     * <p>Фильтр помечен {@code @Component}, поэтому Boot вешает его на {@code /*} сам, — и
     * одновременно он добавляется в цепочку Security через {@code addFilterBefore}. Сегодня это не
     * выстреливает: {@code springSecurityFilterChain} имеет order {@code -100} и отрабатывает
     * первым, а {@code OncePerRequestFilter} ставит атрибут-флаг, из-за которого второй проход
     * становится no-op. Но состояние держится на порядке фильтров: смена порядка или
     * {@code @ConditionalOnProperty} дали бы фильтр, работающий ДО аутентификации на всех URL,
     * включая статику.
     *
     * <p>{@code RateLimitFilter} образцом здесь не является: он не {@code @Component}, а
     * создаётся через {@code new} внутри своего {@code FilterRegistrationBean}, и двойной
     * регистрации у него нет по построению.
     */
    @Bean
    FilterRegistrationBean<OriginValidationFilter> originValidationFilterRegistration(
            OriginValidationFilter filter) {
        FilterRegistrationBean<OriginValidationFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /**
     * Configures the security filter chain for the application.
     *
     * <p><b>CSRF Protection Strategy:</b> CSRF token verification is disabled for {@code /api/**}
     * endpoints because the REST API uses HTTP Basic Authentication with stateless credentials
     * sent in the {@code Authorization} header on every request, which is not automatically
     * attached by browsers in cross-origin requests.
     *
     * <p>The following compensating controls mitigate CSRF risks:
     * <ul>
     *   <li><b>SameSite=Lax cookies</b> — prevents the browser from sending session cookies
     *       with cross-site POST requests (configured in {@code application.properties})</li>
     *   <li><b>{@link OriginValidationFilter}</b> — validates Origin/Referer headers for mutating
     *       requests (POST, PUT, DELETE, PATCH) to ensure they originate from the same host</li>
     *   <li><b>Content-Type enforcement</b> — requires {@code application/json} for request bodies,
     *       blocking cross-site HTML form submissions ({@code application/x-www-form-urlencoded},
     *       {@code multipart/form-data})</li>
     *   <li><b>CORS policy</b> — restricts allowed origins via {@link CorsConfig}</li>
     * </ul>
     *
     * <p><b>Why {@code /ws-status/**} is exempt too.</b> SockJS falls back to HTTP transports when
     * the native WebSocket upgrade does not survive the reverse proxy, and every fallback needs
     * {@code POST} for its send channel ({@code xhr_send}, {@code xhr_streaming}, {@code jsonp_send}),
     * even when the receive channel is a {@code GET}. Without this exemption the {@code CONNECT}
     * frame can never leave, so the dashboard silently degrades to REST polling
     * ({@code static/js/dashboard.js}) and only retries on a page reload. The exemption removes the
     * CSRF <em>token</em> check and nothing else; four independent controls remain:
     * <ol>
     *   <li><b>Authentication is untouched</b> — {@code anyRequest().authenticated()} still applies
     *       to {@code /ws-status/**}.</li>
     *   <li><b>SockJS performs its own server-side Origin check on every transport request</b> when
     *       the {@code Origin} header is present: {@code AbstractSockJsService.checkOrigin} accepts
     *       same-origin requests and otherwise matches the header against the list configured by
     *       {@code WebSocketConfig.registerStompEndpoints}, answering {@code 403} on a mismatch —
     *       exactly the job a CSRF token would do here. A request <em>without</em> an
     *       {@code Origin} header passes ({@code WebUtils.isSameOrigin} returns {@code true}), for
     *       the same reason it does in {@link OriginValidationFilter}: a browser always sends the
     *       header on a cross-origin POST, API-first clients do not.</li>
     *   <li><b>{@code SameSite=Lax}</b> keeps the session cookie off cross-site POSTs, and HTTP
     *       Basic credentials are not auto-attached cross-origin — the same reasoning already
     *       recorded above for {@code /api/**}.</li>
     *   <li><b>The inbound STOMP channel is subscribe-only</b> — the project declares no
     *       {@code @MessageMapping} or {@code @SubscribeMapping} handler at all, and
     *       {@link StompInboundSecurityInterceptor} rejects every client publication frame — every
     *       frame typed {@code SimpMessageType.MESSAGE}, which covers both {@code SEND} and a
     *       hand-crafted server-side {@code MESSAGE} — with a STOMP {@code ERROR} and a closed
     *       session, so a client cannot make the simple broker relay a fabricated status to other
     *       dashboards either.</li>
     * </ol>
     *
     * <p><b>What remains, stated plainly:</b> a client may still {@code SUBSCRIBE} to any
     * {@code /topic/**} destination. The simple broker only relays what the server publishes, so
     * that yields nothing beyond {@code /topic/status}; a subscription whitelist is deliberately
     * not introduced because it would have to track every future topic for no gain.
     *
     * @param http the {@link HttpSecurity} to configure
     * @return the configured {@link SecurityFilterChain}
     * @see OriginValidationFilter
     * @see CorsConfig
     * @see <a href="https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html">
     *     OWASP CSRF Prevention Cheat Sheet</a>
     */
    @Bean
    @Order(2)
    SecurityFilterChain securityFilterChain(HttpSecurity http,
                                              OriginValidationFilter originValidationFilter) {
        try {
            http
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf
                    .ignoringRequestMatchers("/api/**", "/ws-status/**")
                )
                .addFilterBefore(originValidationFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                    // Everything exposed as an endpoint is already handled by the chain above;
                    // this keeps any remaining /actuator path shut rather than letting it fall
                    // through to anyRequest().authenticated().
                    .requestMatchers("/actuator/**").denyAll()
                    .requestMatchers("/css/**", "/js/**", "/fonts/**", "/images/**").permitAll()
                    .requestMatchers("/api/admin/**").hasRole(ROLE_ADMIN)
                    .requestMatchers("/users").hasRole(ROLE_ADMIN)
                    .requestMatchers("/settings", "/config", "/api/config/**").hasRole(ROLE_ADMIN)
                    .requestMatchers("/storages", "/api/storages", "/api/storages/**").hasRole(ROLE_ADMIN)
                    .requestMatchers("/api/exporters/**").hasRole(ROLE_ADMIN)
                    .anyRequest().authenticated()
                )
                .httpBasic(Customizer.withDefaults())
                .formLogin(form -> form
                    .loginPage("/login")
                    .permitAll()
                )
                .logout(logout -> logout
                    .logoutSuccessUrl("/login?logout")
                    .permitAll()
                );

            return http.build();
        } catch (Exception e) {
            throw new BeanCreationException("Error configuring SecurityFilterChain", e);
        }
    }
}
