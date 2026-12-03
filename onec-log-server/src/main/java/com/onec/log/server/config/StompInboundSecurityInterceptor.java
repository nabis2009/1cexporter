package com.onec.log.server.config;

import java.security.Principal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.support.ChannelInterceptor;

/**
 * Makes the inbound STOMP channel subscribe-only: every client publication frame is rejected.
 *
 * <p><b>Why.</b> {@code enableSimpleBroker("/topic")} relays a client publication addressed to
 * {@code /topic/status} to every subscriber, so any authenticated session could push a fabricated
 * export status onto every other dashboard. The only legitimate publisher is the server itself
 * ({@code StatusBroadcastScheduler} via {@code SimpMessagingTemplate}); the dashboard only ever
 * sends {@code CONNECT} and {@code SUBSCRIBE}. Rejecting <em>all</em> client publications —
 * {@code /app/**} included, where no {@code @MessageMapping} handler exists — keeps the invariant
 * fail-closed: the first message handler ever added has to relax this deliberately rather than
 * find the door already open.
 *
 * <p><b>How a frame is recognised.</b> The criterion is {@link SimpMessageType#MESSAGE}, not the
 * STOMP command, because that is precisely what the consumer looks at:
 * {@code SimpleBrokerMessageHandler.handleMessageInternal} branches on the {@code SimpMessageType}
 * and calls {@code sendMessageToSubscribers} for {@code MESSAGE}. Matching on
 * {@code StompCommand.SEND} instead would leave a hole: {@code StompDecoder} resolves the command
 * line with {@code StompCommand.valueOf(…)} and {@code StompSubProtocolHandler} applies no
 * client/server command whitelist, so a hand-crafted frame whose command is the <em>server-side</em>
 * {@code MESSAGE} reaches the channel — and {@code StompCommand.MESSAGE} carries the very same
 * {@code SimpMessageType.MESSAGE}, so the broker relays it exactly like a {@code SEND}. Those two
 * commands are the only ones typed {@code MESSAGE}; heartbeats are typed {@code HEARTBEAT} and
 * pass, and a client-sent {@code CONNECTED}/{@code RECEIPT}/{@code ERROR} is typed {@code OTHER},
 * which the broker ignores anyway.
 *
 * <p>The type criterion is only safe on the <em>client inbound</em> channel: server-side
 * publications travel the broker channel with the same {@code MESSAGE} type, so registering this
 * interceptor there would kill {@code /topic/status}. {@code WebSocketInboundChannelWiringTest}
 * pins the channel.
 *
 * <p><b>Why an exception rather than {@code return null}.</b> A {@code null} silently drops the
 * frame and leaves the session alive — convenient for flooding, invisible to the client. Throwing
 * makes {@code StompSubProtocolHandler} send a STOMP {@code ERROR} frame and close the session
 * with {@code CloseStatus.PROTOCOL_ERROR}, so the cost of a rejected frame is a full re-handshake
 * with authentication, and the log volume is bounded to a couple of entries per session (this
 * {@code WARN} plus Spring's own {@code ERROR}, which prints {@code ex.getMessage()} without a
 * stack trace — the trace only appears at {@code DEBUG}). {@code sendErrorMessage} copies
 * {@code ex.getMessage()} into the {@code message} header of the {@code ERROR} frame sent to the
 * client, which is why the exception carries a short, neutral message and no cause.
 *
 * <p><b>Rejected alternative.</b> {@code @EnableWebSocketSecurity} with an
 * {@code AuthorizationManager<Message<?>>} ({@code simpTypeMatchers(MESSAGE).denyAll()}) is the
 * framework's own way to express this. It was not used because it pulls in
 * {@code spring-security-messaging} and enables CSRF on the STOMP {@code CONNECT} frame by
 * default — the very check {@code SecurityConfig} exempts {@code /ws-status/**} from, for the
 * SockJS fallback transports. A plain {@link ChannelInterceptor} does the one job without undoing
 * that decision.
 *
 * <p>{@code SUBSCRIBE} is deliberately not restricted to a whitelist: the simple broker only relays
 * what the server publishes, so subscribing to an unused {@code /topic/**} destination yields
 * nothing, while a whitelist would have to be kept in sync with every new topic.
 */
final class StompInboundSecurityInterceptor implements ChannelInterceptor {

    private static final Logger LOGGER = LoggerFactory.getLogger(StompInboundSecurityInterceptor.class);

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        if (isClientPublication(message)) {
            String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
            String sessionId = SimpMessageHeaderAccessor.getSessionId(message.getHeaders());
            Principal user = SimpMessageHeaderAccessor.getUser(message.getHeaders());
            LOGGER.warn("Rejected client STOMP publication (SEND/MESSAGE) to '{}' from session {} (user: {}): "
                    + "the inbound channel is subscribe-only",
                    destination, sessionId, user != null ? user.getName() : "anonymous");
            throw new MessageDeliveryException("Client publication frames are not accepted on this channel");
        }
        return message;
    }

    /**
     * Whether the frame is a client publication, judged by the same criterion the simple broker
     * dispatches on — {@link SimpMessageType#MESSAGE}, which covers both {@link StompCommand#SEND}
     * and a spoofed {@link StompCommand#MESSAGE}. Package-private so the unit test can pin the
     * predicate directly.
     */
    static boolean isClientPublication(Message<?> message) {
        return SimpMessageHeaderAccessor.getMessageType(message.getHeaders()) == SimpMessageType.MESSAGE;
    }
}
