package com.onec.log.server.config;

import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins that {@link StompInboundSecurityInterceptor} is actually installed — and installed on the
 * right channel — in a live context.
 *
 * <p>A class that exists but is not registered protects nothing (that mistake has happened before
 * with the content-type enforcer), so the first assertion reads the interceptor list off the
 * {@code clientInboundChannel} bean. The second guards the other direction: the interceptor matches
 * on {@code SimpMessageType.MESSAGE}, which is also the type of the server's own publications, so
 * moving it to the broker or outbound channel would silently kill {@code /topic/status}.
 */
@SpringBootTest
class WebSocketInboundChannelWiringTest {

    @Autowired
    private ApplicationContext context;

    @MockitoBean
    private ExportersManager exportersManager;

    @Test
    void clientInboundChannelHasThePublicationRejectingInterceptor() {
        assertThat(interceptorsOf("clientInboundChannel"))
                .as("the interceptor must be registered on the client inbound channel")
                .anyMatch(StompInboundSecurityInterceptor.class::isInstance);
    }

    @Test
    void brokerAndOutboundChannelsAreNotIntercepted() {
        assertThat(interceptorsOf("brokerChannel"))
                .as("server publications via SimpMessagingTemplate travel the broker channel")
                .noneMatch(StompInboundSecurityInterceptor.class::isInstance);
        assertThat(interceptorsOf("clientOutboundChannel"))
                .as("frames pushed to clients must not be filtered")
                .noneMatch(StompInboundSecurityInterceptor.class::isInstance);
    }

    private java.util.List<?> interceptorsOf(String beanName) {
        return ((AbstractMessageChannel) context.getBean(beanName)).getInterceptors();
    }
}
