package com.onec.log.server.config;

import com.onec.log.server.filter.OriginValidationFilter;
import com.onec.log.server.service.StorageConnectionTester;
import com.onec.log.server.util.ClientIpResolver;
import com.onec.log.starter.OnecLogProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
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
        return new ClientIpResolver(properties.getServer().isTrustForwardedHeaders());
    }

    @Bean
    StorageConnectionTester storageConnectionTester(OnecLogProperties properties) {
        return new StorageConnectionTester(properties.getServer().getTestConnectionTimeoutSec());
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
     * @param http the {@link HttpSecurity} to configure
     * @return the configured {@link SecurityFilterChain}
     * @see OriginValidationFilter
     * @see CorsConfig
     * @see <a href="https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html">
     *     OWASP CSRF Prevention Cheat Sheet</a>
     */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
                                              OriginValidationFilter originValidationFilter) {
        try {
            http
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf
                    .ignoringRequestMatchers("/api/**")
                )
                .addFilterBefore(originValidationFilter, UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> requests
                    .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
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
