package com.onec.log.server.config;

import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the shutdown phase of the WebSocket/STOMP stack on a live context.
 *
 * <p>The phase is not ours to read off the source: {@code WebSocketConfig#getPhase} only feeds
 * {@code AbstractMessageBrokerConfiguration}, which then applies the value to the handlers, the
 * mapping, the channel executors and the broker scheduler. Asserting the beans is the only way to
 * catch either half of the wiring breaking — including Spring changing its defaults on an upgrade.
 *
 * <p>Both bounds matter:
 * <ul>
 *   <li>above {@link WebServerApplicationContext#GRACEFUL_SHUTDOWN_PHASE} — the stack must
 *       stop before the web server starts draining in-flight requests, otherwise a SockJS fallback
 *       transport holds its async request open and the drain waits out the whole phase timeout;
 *   <li>below {@link SmartLifecycle#DEFAULT_PHASE} — "simplifying" the value to the default phase
 *       would put the stack back in the same phase as {@code ExportersManager.start()}, which reads
 *       {@code 1CV8Clst.lst} of every cluster folder — seconds on a network share — leaving handshakes
 *       rejected for that whole window.
 * </ul>
 */
@SpringBootTest
class WebSocketLifecyclePhaseTest {

    @Autowired
    private ApplicationContext context;

    @MockitoBean
    private ExportersManager exportersManager;

    @Test
    void messagingStackStopsBeforeTheHttpDrainAndAfterTheExporters() {
        assertThat(phaseOf("subProtocolWebSocketHandler"))
                .as("WebSocket sessions must be closed before the drain phase begins")
                .isGreaterThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE)
                .isLessThan(SmartLifecycle.DEFAULT_PHASE);

        assertThat(phaseOf("simpleBrokerMessageHandler"))
                .as("the configured phase governs the whole messaging stack, not just the handler")
                .isEqualTo(phaseOf("subProtocolWebSocketHandler"));
    }

    private int phaseOf(String beanName) {
        return ((SmartLifecycle) context.getBean(beanName)).getPhase();
    }
}
