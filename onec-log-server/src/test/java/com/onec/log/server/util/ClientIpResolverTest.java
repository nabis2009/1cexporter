package com.onec.log.server.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientIpResolverTest {

    private static final List<String> INTERNAL = List.of("10.0.0.0/8", "192.168.0.0/16");

    private static MockHttpServletRequest request(String remoteAddr, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        return request;
    }

    @Nested
    @DisplayName("headers not trusted")
    class HeadersNotTrusted {

        private final ClientIpResolver resolver = new ClientIpResolver(false);

        @Test
        void ignoresForwardedFor() {
            assertThat(resolver.resolve(request("198.51.100.1", "203.0.113.7")))
                    .isEqualTo("198.51.100.1");
        }

        @Test
        void ignoresRealIp() {
            MockHttpServletRequest request = request("198.51.100.1", null);
            request.addHeader("X-Real-IP", "203.0.113.7");

            assertThat(resolver.resolve(request)).isEqualTo("198.51.100.1");
        }

        @Test
        void nullRequestYieldsUnknown() {
            assertThat(resolver.resolve(null)).isEqualTo("unknown");
        }

        /**
         * Мок-запросы в существующих тестах фильтров не стабят {@code getRemoteAddr()}, а после
         * этой правки пир участвует в резолвинге — резолвер обязан пережить {@code null}.
         */
        @Test
        void nullPeerYieldsUnknown() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.setRemoteAddr(null);

            assertThat(resolver.resolve(request)).isEqualTo("unknown");
        }
    }

    @Nested
    @DisplayName("single proxy (no trusted-proxies configured)")
    class SingleProxy {

        private final ClientIpResolver resolver = new ClientIpResolver(true);

        /**
         * Ключевое отличие от прежнего поведения: берётся правый элемент — тот, что дописал наш
         * непосредственный пир, а не тот, что прислал клиент.
         */
        @Test
        void takesRightmostEntry() {
            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, 198.51.100.9")))
                    .isEqualTo("198.51.100.9");
        }

        @Test
        void spoofedLeftEntryIsIgnored() {
            assertThat(resolver.resolve(request("10.0.0.5", "1.2.3.4")))
                    .isEqualTo("1.2.3.4");
            assertThat(resolver.resolve(request("10.0.0.5", "evil, 203.0.113.7")))
                    .isEqualTo("203.0.113.7");
        }

        @Test
        void fallsBackToRealIpWhenForwardedForAbsent() {
            MockHttpServletRequest request = request("10.0.0.5", null);
            request.addHeader("X-Real-IP", "203.0.113.7");

            assertThat(resolver.resolve(request)).isEqualTo("203.0.113.7");
        }

        @Test
        void fallsBackToPeerWhenRightmostEntryIsGarbage() {
            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, not-an-ip")))
                    .isEqualTo("10.0.0.5");
        }
    }

    @Nested
    @DisplayName("trusted proxy chain")
    class TrustedProxyChain {

        private final ClientIpResolver resolver = new ClientIpResolver(true, INTERNAL, 10);

        @Test
        void returnsFirstUntrustedEntryFromTheRight() {
            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, 10.0.0.9")))
                    .isEqualTo("203.0.113.7");
        }

        @Test
        void ignoresSpoofedEntriesLeftOfTheRealClient() {
            assertThat(resolver.resolve(
                    request("10.0.0.5", "1.1.1.1, 2.2.2.2, 203.0.113.7, 10.0.0.9")))
                    .isEqualTo("203.0.113.7");
        }

        /**
         * Непосредственный пир не наш — значит и цепочка, которую он прислал, целиком под
         * контролем атакующего.
         */
        @Test
        void untrustedPeerDisablesTheHeaderEntirely() {
            assertThat(resolver.resolve(request("198.51.100.1", "1.2.3.4, 10.0.0.9")))
                    .isEqualTo("198.51.100.1");
        }

        /**
         * Расхождение с «взять крайний левый»: внутренний хост иначе объявил бы себя любым из 16M
         * адресов доверенного диапазона — и ротировал bucket, и подменил бы clientIp в аудите.
         */
        @Test
        void fullyTrustedChainYieldsPeerAddress() {
            assertThat(resolver.resolve(request("10.0.0.5", "10.1.1.1, 192.168.0.7")))
                    .isEqualTo("10.0.0.5");
        }

        @Test
        void malformedEntryStopsTheWalk() {
            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, garbage, 10.0.0.9")))
                    .isEqualTo("10.0.0.5");
        }

        @Test
        void chainLongerThanTheHopLimitIsDiscarded() {
            ClientIpResolver strict = new ClientIpResolver(true, INTERNAL, 2);

            assertThat(strict.resolve(request("10.0.0.5", "1.1.1.1, 2.2.2.2, 203.0.113.7")))
                    .isEqualTo("10.0.0.5");
        }

        @Test
        void oversizedHeaderIsDiscarded() {
            String header = ("203.0.113.7, ").repeat(400);

            assertThat(resolver.resolve(request("10.0.0.5", header))).isEqualTo("10.0.0.5");
        }

        @Test
        void realIpIsReadOnlyBehindATrustedPeer() {
            MockHttpServletRequest trusted = request("10.0.0.5", null);
            trusted.addHeader("X-Real-IP", "203.0.113.7");
            MockHttpServletRequest untrusted = request("198.51.100.1", null);
            untrusted.addHeader("X-Real-IP", "203.0.113.7");

            assertThat(resolver.resolve(trusted)).isEqualTo("203.0.113.7");
            assertThat(resolver.resolve(untrusted)).isEqualTo("198.51.100.1");
        }
    }

    @Nested
    @DisplayName("entry normalization")
    class EntryNormalization {

        private final ClientIpResolver resolver = new ClientIpResolver(true);

        @ParameterizedTest
        @CsvSource({
                "'203.0.113.7',            203.0.113.7",
                "'203.0.113.7:1234',       203.0.113.7",
                "'  203.0.113.7  ',        203.0.113.7",
                "'[2001:db8::1]',          2001:db8::1",
                "'[2001:db8::1]:443',      2001:db8::1",
                "'2001:db8::1',            2001:db8::1",
                "'::1',                    ::1",
                "'2001:db8::192.0.2.1',    2001:db8::192.0.2.1"
        })
        void acceptsIpLiteralForms(String entry, String expected) {
            assertThat(resolver.resolve(request("10.0.0.5", entry))).isEqualTo(expected);
        }

        /**
         * Отбраковка обязана происходить до матчера: {@code abc:evil.example.com} проходит
         * эвристику «похоже на IPv6» и превратил бы заголовок в исходящий DNS-запрос.
         */
        @ParameterizedTest
        @ValueSource(strings = {
                "not-an-ip",
                "evil.example.com",
                "abc:evil.example.com",
                "999.1.1.1",
                "203.0.113.7.8",
                "2001:db8:::1",
                "1:2:3:4:5:6:7",
                "12345::1",
                // Одиночное двоеточие по краю без "::": split даёт восемь непустых групп, поэтому
                // подсчёт групп такую форму пропускал бы.
                "1:2:3:4:5:6:7:8:",
                ":1:2:3:4:5:6:7:8",
                // Мусор после закрывающей скобки: обрезка по ']' отмыла бы его в валидный адрес.
                "[2001:db8::1]junk",
                "[2001:db8::1]:notaport",
                "unknown",
                "_hidden",
                "''"
        })
        void rejectsAnythingThatIsNotALiteral(String entry) {
            assertThat(resolver.resolve(request("10.0.0.5", entry))).isEqualTo("10.0.0.5");
        }
    }

    @Nested
    @DisplayName("configuration")
    class Configuration {

        @Test
        void invalidCidrFailsFast() {
            assertThatThrownBy(() -> new ClientIpResolver(true, List.of("10.0.0.0/99"), 10))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("trusted-proxies");
        }

        @Test
        void blankEntriesAreSkipped() {
            ClientIpResolver resolver = new ClientIpResolver(true, List.of("10.0.0.0/8", "  "), 10);

            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, 10.0.0.9")))
                    .isEqualTo("203.0.113.7");
        }

        @Test
        void plainAddressIsAcceptedAsTrustedProxy() {
            ClientIpResolver resolver = new ClientIpResolver(true, List.of("10.0.0.5"), 10);

            assertThat(resolver.resolve(request("10.0.0.5", "203.0.113.7, 10.0.0.5")))
                    .isEqualTo("203.0.113.7");
        }
    }
}
