package com.onec.log.server.config;

import java.util.List;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final String[] allowedOrigins;

    WebSocketConfig(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins.toArray(String[]::new);
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic");
        config.setApplicationDestinationPrefixes("/app");
    }

    /**
     * Rejects every client publication on the inbound channel — the channel is subscribe-only.
     *
     * <p>Must stay on {@code clientInboundChannel} and nowhere else: the interceptor matches on
     * {@code SimpMessageType.MESSAGE}, which is also the type of the server's own publications on
     * the broker channel. See {@link StompInboundSecurityInterceptor}.
     */
    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new StompInboundSecurityInterceptor());
    }

    /**
     * Stops the whole messaging stack right before the web server drains in-flight requests.
     *
     * <p>Without this override the phase is {@code 0}: {@code WebSocketMessageBrokerConfigurer}
     * returns {@code null} by default, so {@code AbstractMessageBrokerConfiguration.initPhase()}
     * applies {@code 0} to {@code SubProtocolWebSocketHandler}, {@code WebSocketHandlerMapping},
     * the broker handler, the channel executors and the broker task scheduler alike. Shutdown runs
     * phases in descending order, so the stack would stop <em>after</em> the connector is already
     * dead — sessions get closed over a corpse, and, worse, a SockJS fallback transport keeps its
     * {@code startAsync()} request open across the drain. Tomcat counts such a request as active
     * ({@code GracefulShutdown#isActive} reads {@code getInProgressAsyncCount()}), so the drain
     * would burn the whole {@code spring.lifecycle.timeout-per-shutdown-phase} waiting for a
     * session nobody is going to end.
     *
     * <p>The value is {@code GRACEFUL_SHUTDOWN_PHASE + 1} rather than {@link
     * org.springframework.context.SmartLifecycle#DEFAULT_PHASE}: startup walks phases in ascending
     * order, and {@code DEFAULT_PHASE} would put the stack in the same phase as
     * {@code ExportersManager.start()}, which reads {@code 1CV8Clst.lst} of every cluster folder —
     * seconds of window on a network share. One past the drain phase keeps the gap down to a
     * single no-op start.
     *
     * <p>A narrow window still exists: the stack now starts after Tomcat accepts connections, and
     * a handshake landing inside it is rejected. The dashboard falls back to REST polling in that
     * case, shows the degradation in the UI and retries the handshake every 30 seconds, so a
     * rejection inside this window heals on its own ({@code dashboard.js}).
     */
    @Override
    public Integer getPhase() {
        return WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE + 1;
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws-status")
                .setAllowedOrigins(allowedOrigins)
                .withSockJS();
    }
}
