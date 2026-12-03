package com.onec.log.server.config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompDecoder;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Pins the predicate of {@link StompInboundSecurityInterceptor}: every client publication is
 * rejected, everything a subscribe-only client legitimately sends passes through untouched.
 */
class StompInboundSecurityInterceptorTest {

    private final StompInboundSecurityInterceptor interceptor = new StompInboundSecurityInterceptor();
    private final MessageChannel channel = mock(MessageChannel.class);

    @Test
    void rejectsSendToTopic() {
        Message<byte[]> send = stomp(StompCommand.SEND, "/topic/status");

        assertThatThrownBy(() -> interceptor.preSend(send, channel))
                .isInstanceOf(MessageDeliveryException.class)
                .hasNoCause();
    }

    @Test
    void rejectsSendToApplicationPrefixEvenThoughNoHandlerExists() {
        Message<byte[]> send = stomp(StompCommand.SEND, "/app/anything");

        assertThatThrownBy(() -> interceptor.preSend(send, channel))
                .as("the rule is fail-closed: a future @MessageMapping must relax it deliberately")
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void rejectsMessageTypedFrameWithoutStompCommand() {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setDestination("/topic/status");
        Message<byte[]> message = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());

        assertThatThrownBy(() -> interceptor.preSend(message, channel))
                .isInstanceOf(MessageDeliveryException.class);
    }

    /**
     * The defect class this pins: a client that hand-writes the <em>server-side</em> {@code MESSAGE}
     * command line. {@code StompDecoder} resolves it with {@code StompCommand.valueOf}, and
     * {@code StompSubProtocolHandler} applies no client/server command whitelist, so the frame
     * reaches this channel — carrying {@code SimpMessageType.MESSAGE}, which is exactly what
     * {@code SimpleBrokerMessageHandler} relays to subscribers. Decoded here by the real decoder so
     * the test cannot drift into asserting on a shape no client can actually produce.
     */
    @Test
    void rejectsRawMessageFrameSpoofingServerCommand() {
        byte[] rawFrame = "MESSAGE\ndestination:/topic/status\n\n{\"fake\":1}\u0000"
                .getBytes(StandardCharsets.UTF_8);

        List<Message<byte[]>> decoded = new StompDecoder().decode(ByteBuffer.wrap(rawFrame));

        assertThat(decoded).singleElement().satisfies(frame -> assertThat(
                SimpMessageHeaderAccessor.getMessageType(frame.getHeaders()))
                .as("the decoder accepts the server command and types it MESSAGE")
                .isEqualTo(SimpMessageType.MESSAGE));
        assertThatThrownBy(() -> interceptor.preSend(decoded.get(0), channel))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void passesNonPublicationFramesUntouched() {
        for (StompCommand command : new StompCommand[] {
                StompCommand.CONNECT, StompCommand.SUBSCRIBE, StompCommand.UNSUBSCRIBE, StompCommand.DISCONNECT,
                StompCommand.ACK, StompCommand.NACK, StompCommand.RECEIPT, StompCommand.ERROR}) {
            Message<byte[]> frame = stomp(command, "/topic/status");

            assertThat(interceptor.preSend(frame, channel))
                    .as("%s is typed %s, which the simple broker never relays to subscribers",
                            command, command.getMessageType())
                    .isSameAs(frame);
        }
    }

    @Test
    void rejectsEverySimpMessageTypedFrameTheBrokerWouldRelay() {
        for (StompCommand command : StompCommand.values()) {
            if (command.getMessageType() != SimpMessageType.MESSAGE) {
                continue;
            }

            assertThatThrownBy(() -> interceptor.preSend(stomp(command, "/topic/status"), channel))
                    .as("%s is typed MESSAGE, so SimpleBrokerMessageHandler would relay it to subscribers", command)
                    .isInstanceOf(MessageDeliveryException.class);
        }
    }

    @Test
    void passesHeartbeatWhichCarriesNoCommand() {
        Message<byte[]> heartbeat = MessageBuilder.createMessage(new byte[0],
                StompHeaderAccessor.createForHeartbeat().getMessageHeaders());

        assertThat(interceptor.preSend(heartbeat, channel)).isSameAs(heartbeat);
    }

    private static Message<byte[]> stomp(StompCommand command, String destination) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setDestination(destination);
        accessor.setSessionId("s1");
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }
}
