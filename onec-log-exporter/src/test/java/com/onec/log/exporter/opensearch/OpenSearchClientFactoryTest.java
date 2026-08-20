package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OpenSearchClientFactoryTest {

    @Nested
    class FixIndexNameTest {

        @Test
        void shouldReplaceBackslash() {
            assertThat(OpenSearchClientFactory.fixIndexName("event\\log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceForwardSlash() {
            assertThat(OpenSearchClientFactory.fixIndexName("event/log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceAsterisk() {
            assertThat(OpenSearchClientFactory.fixIndexName("event*log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceQuestionMark() {
            assertThat(OpenSearchClientFactory.fixIndexName("event?log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceDoubleQuote() {
            assertThat(OpenSearchClientFactory.fixIndexName("event\"log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceLessThan() {
            assertThat(OpenSearchClientFactory.fixIndexName("event<log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceGreaterThan() {
            assertThat(OpenSearchClientFactory.fixIndexName("event>log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplacePipe() {
            assertThat(OpenSearchClientFactory.fixIndexName("event|log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceSpace() {
            assertThat(OpenSearchClientFactory.fixIndexName("event log")).isEqualTo("event_log");
        }

        @Test
        void shouldReplaceMultipleForbiddenChars() {
            assertThat(OpenSearchClientFactory.fixIndexName("a\\b/c*d?e\"f<g>h|i j"))
                    .isEqualTo("a_b_c_d_e_f_g_h_i_j");
        }

        @Test
        void shouldStripLeadingDash() {
            assertThat(OpenSearchClientFactory.fixIndexName("-myindex")).isEqualTo("myindex");
        }

        @Test
        void shouldStripLeadingPlus() {
            assertThat(OpenSearchClientFactory.fixIndexName("+myindex")).isEqualTo("myindex");
        }

        @Test
        void shouldStripLeadingUnderscore() {
            assertThat(OpenSearchClientFactory.fixIndexName("_myindex")).isEqualTo("myindex");
        }

        @Test
        void shouldStripMultipleLeadingSpecialChars() {
            assertThat(OpenSearchClientFactory.fixIndexName("-+_--myindex")).isEqualTo("myindex");
        }

        @Test
        void shouldHandleCombinedForbiddenAndLeadingChars() {
            assertThat(OpenSearchClientFactory.fixIndexName("-+bad_index*name<>/\\|"))
                    .isEqualTo("bad_index_name_____");
        }

        @Test
        void shouldReturnSameForCleanName() {
            assertThat(OpenSearchClientFactory.fixIndexName("eventlog-202301")).isEqualTo("eventlog-202301");
        }

        @Test
        void shouldReturnEmptyForAllSpecialChars() {
            assertThat(OpenSearchClientFactory.fixIndexName("-+_")).isEmpty();
        }

        @Test
        void shouldHandleEmptyString() {
            assertThat(OpenSearchClientFactory.fixIndexName("")).isEmpty();
        }

        @Test
        void shouldThrowNpeForNullInput() {
            assertThatThrownBy(() -> OpenSearchClientFactory.fixIndexName(null))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    class IsConnectionErrorTest {

        @Test
        void shouldReturnTrueForDirectIOException() {
            assertThat(OpenSearchClientFactory.isConnectionError(new IOException("connection refused")))
                    .isTrue();
        }

        @Test
        void shouldReturnTrueForConnectException() {
            assertThat(OpenSearchClientFactory.isConnectionError(new ConnectException("refused")))
                    .isTrue();
        }

        @Test
        void shouldReturnTrueForSocketTimeoutException() {
            assertThat(OpenSearchClientFactory.isConnectionError(new SocketTimeoutException("timeout")))
                    .isTrue();
        }

        @Test
        void shouldReturnTrueForNestedIOException() {
            var wrapper = new RuntimeException("wrap", new IOException("nested"));
            assertThat(OpenSearchClientFactory.isConnectionError(wrapper)).isTrue();
        }

        @Test
        void shouldReturnTrueForDeeplyNestedIOException() {
            var ioex = new IOException("deep");
            var level3 = new RuntimeException("level3", ioex);
            var level2 = new RuntimeException("level2", level3);
            var level1 = new RuntimeException("level1", level2);

            assertThat(OpenSearchClientFactory.isConnectionError(level1)).isTrue();
        }

        @Test
        void shouldReturnFalseForNonIOException() {
            assertThat(OpenSearchClientFactory.isConnectionError(new IllegalArgumentException("bad arg")))
                    .isFalse();
        }

        @Test
        void shouldReturnFalseForNull() {
            assertThat(OpenSearchClientFactory.isConnectionError(null)).isFalse();
        }

        @Test
        void shouldReturnFalseForNonIOExceptionChain() {
            var wrapper = new RuntimeException("wrap", new IllegalStateException("state"));
            assertThat(OpenSearchClientFactory.isConnectionError(wrapper)).isFalse();
        }

        @Test
        @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
        void shouldHandleCyclicCauseChain() {
            var ex1 = new MutableCauseException("ex1");
            var ex2 = new MutableCauseException("ex2");
            ex1.setCause(ex2);
            ex2.setCause(ex1);

            assertThat(OpenSearchClientFactory.isConnectionError(ex1)).isFalse();
        }

        @Test
        void shouldRespectDepthLimitWithoutIOException() {
            // Цепочка собирается снизу вверх, чтобы IOException оказался глубже предела обхода:
            // сверху 16 RuntimeException, а обход останавливается на десятом звене.
            Throwable current = new IOException("too deep");
            for (int i = 0; i <= 15; i++) {
                current = new RuntimeException("depth-" + i, current);
            }

            assertThat(OpenSearchClientFactory.isConnectionError(current)).isFalse();
        }

        @Test
        @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
        void shouldHandleSelfReferencingCause() {
            var ex = new MutableCauseException("self");
            ex.setCause(ex);

            assertThat(OpenSearchClientFactory.isConnectionError(ex)).isFalse();
        }
    }

    /**
     * Исключение с произвольной причиной — в том числе замыкающей цикл или указывающей на себя.
     *
     * <p>Штатными средствами такую цепочку не собрать: {@code initCause} запрещает и себя, и
     * повторную установку, а прямая запись поля {@code Throwable.cause} рефлексией требует
     * {@code --add-opens java.base/java.lang=ALL-UNNAMED} и на JDK 16+ без него падает с
     * {@code InaccessibleObjectException}. Раньше эти три теста именно так и уходили в
     * {@code assumeTrue(false)} — то есть не выполнялись ни на CI, ни локально, ни разу.
     * Переопределённый {@link #getCause()} даёт ровно тот же обходной путь, что и рефлексия:
     * {@code isConnectionError} ходит по цепочке только через него.
     *
     * <p>{@code @Timeout} на вызывающих тестах — часть проверки. Ограничитель глубины и проверка
     * {@code cause == current} дублируют друг друга, поэтому снятие любого одного из них тесты
     * не valит; смысл в том, что снятие обоих обернётся вечным циклом, а он должен падать
     * тестом, а не вешать пайплайн.
     */
    private static final class MutableCauseException extends RuntimeException {

        private transient Throwable cause;

        MutableCauseException(String message) {
            super(message);
        }

        void setCause(Throwable cause) {
            this.cause = cause;
        }

        @Override
        public synchronized Throwable getCause() {
            return cause;
        }
    }

    @Nested
    class CalculateDelayTest {

        @Test
        void shouldReturnBaseDelayForAttemptZero() {
            assertThat(OpenSearchClientFactory.calculateDelay(0, Duration.ofSeconds(30)))
                    .isEqualTo(1000L);
        }

        @Test
        void shouldDoubleDelayForEachAttempt() {
            assertThat(OpenSearchClientFactory.calculateDelay(1, Duration.ofSeconds(30)))
                    .isEqualTo(2000L);
            assertThat(OpenSearchClientFactory.calculateDelay(2, Duration.ofSeconds(30)))
                    .isEqualTo(4000L);
        }

        @Test
        void shouldClampToMaxRetryTimeout() {
            assertThat(OpenSearchClientFactory.calculateDelay(20, Duration.ofMillis(100)))
                    .isEqualTo(100L);
        }

        @ParameterizedTest
        @NullSource
        void shouldUseDefaultMaxDelayWhenNull(Duration nullDuration) {
            long delay = OpenSearchClientFactory.calculateDelay(0, nullDuration);
            assertThat(delay).isEqualTo(1000L);
        }

        @Test
        void shouldUseDefaultMaxDelayOf30sWhenNull() {
            long delay = OpenSearchClientFactory.calculateDelay(20, null);
            assertThat(delay).isEqualTo(30_000L);
        }
    }

    @Nested
    class SleepWithBackoffTest {

        @Test
        void shouldNotThrowForAttemptZero() {
            assertThatCode(() -> OpenSearchClientFactory.sleepWithBackoff(0, Duration.ofMillis(50)))
                    .doesNotThrowAnyException();
        }

        @Test
        void shouldClampDelayToMaxRetryTimeout() {
            long startTime = System.nanoTime();
            OpenSearchClientFactory.sleepWithBackoff(20, Duration.ofMillis(50));
            long elapsed = (System.nanoTime() - startTime) / 1_000_000;

            assertThat(elapsed).isLessThan(500);
        }

        @ParameterizedTest
        @NullSource
        void shouldUseDefaultMaxDelayWhenNull(Duration nullDuration) {
            assertThatCode(() -> OpenSearchClientFactory.sleepWithBackoff(0, nullDuration))
                    .doesNotThrowAnyException();
        }

        @Test
        void shouldSleepApproximatelyCorrectDuration() {
            long startTime = System.nanoTime();
            OpenSearchClientFactory.sleepWithBackoff(0, Duration.ofMillis(50));
            long elapsed = (System.nanoTime() - startTime) / 1_000_000;

            assertThat(elapsed).isBetween(5L, 500L);
        }

        @Test
        void shouldExponentiallyIncrease() {
            long delay0 = OpenSearchClientFactory.calculateDelay(0, Duration.ofMillis(30_000));
            long delay1 = OpenSearchClientFactory.calculateDelay(1, Duration.ofMillis(30_000));
            long delay2 = OpenSearchClientFactory.calculateDelay(2, Duration.ofMillis(30_000));

            assertThat(delay1).isGreaterThan(delay0);
            assertThat(delay2).isGreaterThan(delay1);
            assertThat(delay1).isEqualTo(delay0 * 2);
        }
    }

    @Nested
    class ConfigureAuthenticationTest {

        @Test
        void shouldNotCallSetHttpClientConfigCallbackForNoneAuthWithSslEnabled() throws Exception {
            OpenSearchNode node = new OpenSearchNode(
                    "https://localhost:9200",
                    AuthenticationType.NONE,
                    null, null,
                    null, null,
                    true
            );
            var builder = spy(createTransportBuilder());

            OpenSearchClientFactory.configureAuthentication(builder, node);

            verify(builder, never()).setHttpClientConfigCallback(any());
        }

        @ParameterizedTest
        @MethodSource("nodesRequiringHttpClientCallback")
        void shouldCallCallbackWhenAuthOrSslRequiresIt(OpenSearchNode node) throws Exception {
            var builder = spy(createTransportBuilder());

            OpenSearchClientFactory.configureAuthentication(builder, node);

            verify(builder).setHttpClientConfigCallback(any());
        }

        static Stream<Arguments> nodesRequiringHttpClientCallback() {
            return Stream.of(
                    // SSL enabled + auth
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.BASIC, null, null, "admin", "secret", true)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.BASIC, null, null, null, null, true)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.API_KEY, "my-id", "my-api-key", null, null, true)),
                    // SSL disabled (insecure connection manager)
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.BASIC, null, null, "admin", "secret", false)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.API_KEY, "my-id", "my-api-key", null, null, false)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.NONE, null, null, null, null, false))
            );
        }

        @ParameterizedTest
        @MethodSource("invalidApiKeyCredentials")
        void shouldThrowForApiKeyWithMissingCredentials(String id, String apiKey) throws Exception {
            OpenSearchNode node = new OpenSearchNode(
                    "https://localhost:9200",
                    AuthenticationType.API_KEY,
                    id, apiKey,
                    null, null,
                    true
            );
            var builder = createTransportBuilder();

            assertThatThrownBy(() -> OpenSearchClientFactory.configureAuthentication(builder, node))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("id and apiKey");
        }

        static Stream<Arguments> invalidApiKeyCredentials() {
            return Stream.of(
                    Arguments.of(null, "my-api-key"),
                    Arguments.of("my-id", null),
                    Arguments.of(null, null)
            );
        }

        @ParameterizedTest
        @MethodSource("sslDisabledBuildNodes")
        void shouldBuildTransportWhenSslDisabled(OpenSearchNode node) throws Exception {
            var builder = createTransportBuilder();

            OpenSearchClientFactory.configureAuthentication(builder, node);

            try (var transport = builder.build()) {
                assertThat(transport).isNotNull();
            }
        }

        static Stream<Arguments> sslDisabledBuildNodes() {
            return Stream.of(
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.NONE, null, null, null, null, false)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.API_KEY, "test-id", "test-key", null, null, false)),
                    Arguments.of(new OpenSearchNode("https://localhost:9200",
                            AuthenticationType.BASIC, null, null, "admin", "pass", false))
            );
        }

        private ApacheHttpClient5TransportBuilder createTransportBuilder() throws Exception {
            var httpHost = HttpHost.create("https://localhost:9200");
            return ApacheHttpClient5TransportBuilder.builder(httpHost);
        }

    }

    @Nested
    class ConnectedClientTest {

        @Test
        void shouldNotThrowWhenTransportIsNull() {
            var connectedClient = new OpenSearchClientFactory.ConnectedClient(null, null, null);

            assertThatCode(connectedClient::close).doesNotThrowAnyException();
        }

        @Test
        void shouldHandleTransportIOExceptionOnClose() throws IOException {
            var transport = mock(OpenSearchTransport.class);
            doThrow(new IOException("transport close error")).when(transport).close();

            var connectedClient = new OpenSearchClientFactory.ConnectedClient(null, null, transport);

            assertThatCode(connectedClient::close).doesNotThrowAnyException();

            verify(transport).close();
        }
    }
}
