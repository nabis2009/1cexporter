package com.onec.log.server.config;

import com.onec.log.manager.ExportersManager;
import com.onec.log.server.service.WebSocketSessionTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.messaging.Message;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Exercises the subscribe-only invariant of {@code /ws-status} through a real STOMP client, both
 * ways round: the dashboard's own path has to keep working, and a client publication has to be
 * refused.
 *
 * <p>This is the layer neither existing test can reach. {@code StompInboundSecurityInterceptorTest}
 * pins the predicate on hand-built messages and {@code WebSocketInboundChannelWiringTest} pins the
 * channel the interceptor sits on, but both stop short of the transport: neither would notice if
 * the {@code MessageDeliveryException} were swallowed somewhere between the channel and
 * {@code StompSubProtocolHandler}, or if the very same interceptor also killed the server's own
 * publications on their way out.
 *
 * <p><b>Why there is no timeout-based "the frame did not arrive" assertion.</b> Waiting out a
 * timeout to prove a negative is the flakiest shape a test can take, and it gets slower the more
 * headroom it is given. The proof here is positional instead: the server publishes A, the attacker
 * pushes a fabricated frame, the server publishes B, and the observing subscriber must see exactly
 * {@code [A, B]}. A relayed forgery would have to appear between them — the attacker's frame is
 * fully processed (rejected, session closed) before B is published — so the sequence itself carries
 * the negative, and nothing anywhere waits on a clock.
 *
 * <p><b>What this does not cover.</b> The forged frame is a plain {@code SEND}, which is what the
 * dashboard's client library can produce. The other half of the interceptor's reasoning — that a
 * hand-crafted frame carrying the <em>server-side</em> {@code StompCommand.MESSAGE} reaches the
 * channel with the same {@code SimpMessageType} — stays pinned at the unit level by
 * {@code StompInboundSecurityInterceptorTest}, because {@code DefaultStompSession} will only ever
 * emit {@code SEND}; forging the command needs a raw framing client this test does not build.
 *
 * <p><b>Why the sender side is asserted too.</b> Order alone cannot tell "rejected" from "silently
 * dropped": an interceptor returning {@code null} would keep the sequence intact while leaving the
 * session alive for the next attempt, and that is a difference the next edit to the interceptor
 * could erase unnoticed. Hence the STOMP {@code ERROR} frame and the closed session are asserted on
 * the attacker's own session.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StompSubscribeOnlyIntegrationTest {

    private static final String TOPIC = "/topic/status";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Autowired
    private SimpMessagingTemplate broker;

    @Autowired
    private ApplicationContext context;

    @MockitoBean
    private ExportersManager exportersManager;

    /**
     * The off switch for {@code StatusBroadcastScheduler}, which would otherwise push a real status
     * frame onto {@code /topic/status} every two seconds and turn the exact
     * {@code [A, B]} sequence below into a lottery. The scheduler skips its run whenever
     * {@code hasActiveSessions()} is false, which is what the unstubbed mock returns.
     */
    @MockitoBean
    private WebSocketSessionTracker sessionTracker;

    private ThreadPoolTaskScheduler heartbeatScheduler;
    private WebSocketStompClient stompClient;
    private final List<StompSession> openedSessions = new ArrayList<>();

    /**
     * A SockJS client rather than a bare {@code StandardWebSocketClient}, because
     * {@code registerStompEndpoints} declares {@code withSockJS()}: that maps {@code /ws-status/**}
     * to the SockJS handler and leaves no plain WebSocket endpoint at {@code /ws-status} to connect
     * to. It is also what the dashboard uses ({@code static/js/dashboard.js}).
     *
     * <p>The scheduler is not optional decoration: {@code WebSocketStompClient} asserts one is set
     * whenever heartbeats are enabled, and they are by default.
     */
    @BeforeEach
    void startClient() {
        heartbeatScheduler = new ThreadPoolTaskScheduler();
        heartbeatScheduler.setPoolSize(1);
        heartbeatScheduler.setThreadNamePrefix("stomp-test-heartbeat-");
        heartbeatScheduler.initialize();

        stompClient = new WebSocketStompClient(
                new SockJsClient(List.of(new WebSocketTransport(new StandardWebSocketClient()))));
        stompClient.setMessageConverter(new StringMessageConverter());
        stompClient.setTaskScheduler(heartbeatScheduler);
        stompClient.start();
    }

    @AfterEach
    void stopClient() {
        openedSessions.forEach(session -> {
            if (session.isConnected()) {
                session.disconnect();
            }
        });
        openedSessions.clear();
        stompClient.stop();
        heartbeatScheduler.shutdown();
    }

    @Test
    void subscriberReceivesWhatTheServerPublishes() throws Exception {
        BlockingQueue<String> received = subscribe(connect(new RecordingSessionHandler()));

        broker.convertAndSend(TOPIC, "status-update");

        assertThat(nextFrame(received))
                .as("the dashboard's only source of live status is a server publication on " + TOPIC)
                .isEqualTo("status-update");
    }

    @Test
    void clientPublicationIsRefusedAndNeverReachesOtherSubscribers() throws Exception {
        BlockingQueue<String> observed = subscribe(connect(new RecordingSessionHandler()));

        RecordingSessionHandler attackerHandler = new RecordingSessionHandler();
        StompSession attacker = connect(attackerHandler);

        broker.convertAndSend(TOPIC, "before");
        assertThat(nextFrame(observed))
                .as("the sequence needs a known starting point before the forgery is attempted")
                .isEqualTo("before");

        attacker.send(TOPIC, "forged-status");

        assertThat(attackerHandler.errorMessages.poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                .as("a rejected publication must come back as a STOMP ERROR frame — a silently "
                        + "dropped frame would leave the sender free to retry")
                .isNotNull()
                .contains("not accepted");
        assertThat(attackerHandler.transportClosed.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS))
                .as("the session must be closed, so the cost of a forged frame is a full "
                        + "re-handshake with authentication")
                .isTrue();
        assertThat(attacker.isConnected()).isFalse();

        broker.convertAndSend(TOPIC, "after");

        assertThat(nextFrame(observed))
                .as("the frame following 'before' must be the server's own 'after': anything else "
                        + "means the forgery was relayed to the other dashboards")
                .isEqualTo("after");
        assertThat(observed)
                .as("nothing beyond the two server publications reached the subscriber")
                .isEmpty();
    }

    private StompSession connect(RecordingSessionHandler handler) throws Exception {
        WebSocketHttpHeaders handshakeHeaders = new WebSocketHttpHeaders();
        handshakeHeaders.add("Authorization", basicAuth("admin", "admin"));

        StompSession session = stompClient
                .connectAsync("http://localhost:" + port + "/ws-status", handshakeHeaders, handler)
                .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        openedSessions.add(session);
        return session;
    }

    /**
     * Subscribes and waits until the broker itself has registered the subscription.
     *
     * <p>{@code StompSession.subscribe} only hands the frame to the transport; the broker registers
     * it a channel hop later, on another thread. Publishing before that hop completes would drop
     * the message on the floor — the simple broker has no replay — so the wait reads the broker's
     * own {@code SubscriptionRegistry} instead of guessing at a delay.
     *
     * <p>The wait looks for a session id that was not registered a moment ago rather than for this
     * session's own: the registry is keyed by the <em>server's</em> WebSocket session id, while
     * {@code StompSession#getSessionId} returns the id the client minted for itself. A plain count
     * would not do either — {@code @AfterEach} disconnects, but the broker unregisters the previous
     * test method's subscription asynchronously, so a leftover entry would satisfy
     * "at least one subscriber" before this subscription had landed.
     */
    private BlockingQueue<String> subscribe(StompSession session) {
        Set<String> alreadyRegistered = registeredSubscribers();
        BlockingQueue<String> payloads = new LinkedBlockingQueue<>();
        session.subscribe(TOPIC, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                payloads.add((String) payload);
            }
        });
        await().atMost(TIMEOUT).until(() -> registeredSubscribers().stream()
                .anyMatch(id -> !alreadyRegistered.contains(id)));
        return payloads;
    }

    private Set<String> registeredSubscribers() {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setDestination(TOPIC);
        Message<byte[]> probe = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
        SimpleBrokerMessageHandler brokerHandler =
                context.getBean("simpleBrokerMessageHandler", SimpleBrokerMessageHandler.class);
        return Set.copyOf(brokerHandler.getSubscriptionRegistry().findSubscriptions(probe).keySet());
    }

    /** The next frame on the subscription, or {@code null} if none arrives within {@link #TIMEOUT}. */
    private static String nextFrame(BlockingQueue<String> queue) throws InterruptedException {
        return queue.poll(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }

    private static String basicAuth(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Records the frames a session handler can see. That is exactly one kind — STOMP {@code ERROR}
     * — because {@code DefaultStompSession} routes everything a subscription asked for to the
     * per-subscription {@code StompFrameHandler} and only falls back to the session handler for
     * errors. The body of an ERROR frame sent by {@code StompSubProtocolHandler} is empty; the text
     * travels in the {@code message} header.
     */
    private static final class RecordingSessionHandler extends StompSessionHandlerAdapter {

        private final BlockingQueue<String> errorMessages = new LinkedBlockingQueue<>();
        private final CountDownLatch transportClosed = new CountDownLatch(1);

        @Override
        public Type getPayloadType(StompHeaders headers) {
            return String.class;
        }

        @Override
        public void handleFrame(StompHeaders headers, Object payload) {
            errorMessages.add(String.valueOf(headers.getFirst(StompHeaderAccessor.STOMP_MESSAGE_HEADER)));
        }

        @Override
        public void handleTransportError(StompSession session, Throwable exception) {
            transportClosed.countDown();
        }
    }
}
