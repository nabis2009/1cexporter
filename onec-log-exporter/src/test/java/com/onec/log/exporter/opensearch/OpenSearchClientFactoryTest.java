package com.onec.log.exporter.opensearch;

import com.onec.log.exporter.auth.AuthenticationType;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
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
        void shouldFindIOExceptionBelowTheFormerDepthLimit() {
            // Обход шёл не дальше десятого звена, пока не перешёл на ExceptionUtils.causeChain: от
            // кольца теперь защищает память о пройденных звеньях, а не предел глубины. Сверху
            // 16 RuntimeException, IOException — под ними.
            Throwable current = new IOException("deep");
            for (int i = 0; i <= 15; i++) {
                current = new RuntimeException("depth-" + i, current);
            }

            assertThat(OpenSearchClientFactory.isConnectionError(current)).isTrue();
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
     * Исключение с произвольной причиной — в том числе замыкающей кольцо или указывающей на себя.
     *
     * <p>Кольцо из двух звеньев собирается и штатно ({@code a.initCause(b); b.initCause(a)}), а
     * самоссылку {@code initCause} запрещает; прямая запись поля {@code Throwable.cause} рефлексией
     * на JDK 16+ без {@code --add-opens java.base/java.lang=ALL-UNNAMED} падает с
     * {@code InaccessibleObjectException}. Переопределённый {@link #getCause()} даёт и то и другое:
     * {@code isConnectionError} ходит по цепочке только через него.
     *
     * <p>{@code @Timeout} на вызывающих тестах — часть проверки: от вечного цикла на такой цепочке
     * защищает только память о пройденных звеньях в {@code ExceptionUtils.causeChain}, и её снятие
     * должно падать тестом, а не вешать пайплайн.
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
