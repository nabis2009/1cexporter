package com.onec.log.cli.commands;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ResolvedAuth")
class ResolvedAuthTest {

    @Nested
    @DisplayName("resolve() - No credentials")
    class NoCredentials {

        @Test
        @DisplayName("should return None when all parameters are null")
        void shouldReturnNoneWhenAllNull() {
            var result = ResolvedAuth.resolve(null, null, null, null);
            assertThat(result).isInstanceOf(ResolvedAuth.None.class);
        }

        @Test
        @DisplayName("should return None when all parameters are blank")
        void shouldReturnNoneWhenAllBlank() {
            var result = ResolvedAuth.resolve("", "", "", "");
            assertThat(result).isInstanceOf(ResolvedAuth.None.class);
        }

        @Test
        @DisplayName("should return None when all parameters are whitespace")
        void shouldReturnNoneWhenAllWhitespace() {
            var result = ResolvedAuth.resolve("   ", "  ", "  ", "  ");
            assertThat(result).isInstanceOf(ResolvedAuth.None.class);
        }
    }

    @Nested
    @DisplayName("resolve() - API Key")
    class ApiKeyAuth {

        @Test
        @DisplayName("should parse API key with colon separator into id and key")
        void shouldParseApiKeyWithColon() {
            var result = ResolvedAuth.resolve("myId:mySecret", null, null, null);

            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
            var apiKey = (ResolvedAuth.ApiKey) result;
            assertThat(apiKey.id()).isEqualTo("myId");
            assertThat(apiKey.apiKey()).isEqualTo("mySecret");
        }

        @Test
        @DisplayName("should handle API key with multiple colons (split limit 2)")
        void shouldHandleApiKeyWithMultipleColons() {
            var result = ResolvedAuth.resolve("id:key:extra:data", null, null, null);

            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
            var apiKey = (ResolvedAuth.ApiKey) result;
            assertThat(apiKey.id()).isEqualTo("id");
            assertThat(apiKey.apiKey()).isEqualTo("key:extra:data");
        }

        @Test
        @DisplayName("should use empty id when API key has no colon")
        void shouldUseEmptyIdWhenNoColon() {
            var result = ResolvedAuth.resolve("plainApiKey", null, null, null);

            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
            var apiKey = (ResolvedAuth.ApiKey) result;
            assertThat(apiKey.id()).isEmpty();
            assertThat(apiKey.apiKey()).isEqualTo("plainApiKey");
        }

        @Test
        @DisplayName("should prioritize API key over bearer token")
        void shouldPrioritizeApiKeyOverBearer() {
            var result = ResolvedAuth.resolve("myKey", "myToken", null, null);
            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
        }

        @Test
        @DisplayName("should prioritize API key over basic auth")
        void shouldPrioritizeApiKeyOverBasic() {
            var result = ResolvedAuth.resolve("myKey", null, "user", "pass");
            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
        }

        @Test
        @DisplayName("should prioritize API key over all other auth methods")
        void shouldPrioritizeApiKeyOverAll() {
            var result = ResolvedAuth.resolve("myKey", "myToken", "user", "pass");
            assertThat(result).isInstanceOf(ResolvedAuth.ApiKey.class);
        }
    }

    @Nested
    @DisplayName("resolve() - Bearer token")
    class BearerAuth {

        @Test
        @DisplayName("should return Bearer when token is provided")
        void shouldReturnBearerWhenTokenProvided() {
            var result = ResolvedAuth.resolve(null, "myBearerToken", null, null);

            assertThat(result).isInstanceOf(ResolvedAuth.Bearer.class);
            var bearer = (ResolvedAuth.Bearer) result;
            assertThat(bearer.token()).isEqualTo("myBearerToken");
        }

        @Test
        @DisplayName("should prioritize bearer token over basic auth")
        void shouldPrioritizeBearerOverBasic() {
            var result = ResolvedAuth.resolve(null, "token", "user", "pass");
            assertThat(result).isInstanceOf(ResolvedAuth.Bearer.class);
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should skip bearer token when blank or null")
        void shouldSkipBearerWhenBlank(String bearerToken) {
            var result = ResolvedAuth.resolve(null, bearerToken, "user", "pass");
            assertThat(result).isInstanceOf(ResolvedAuth.Basic.class);
        }
    }

    @Nested
    @DisplayName("resolve() - Basic auth")
    class BasicAuth {

        @Test
        @DisplayName("should return Basic when user and password provided")
        void shouldReturnBasicWhenUserAndPasswordProvided() {
            var result = ResolvedAuth.resolve(null, null, "admin", "secret");

            assertThat(result).isInstanceOf(ResolvedAuth.Basic.class);
            var basic = (ResolvedAuth.Basic) result;
            assertThat(basic.userName()).isEqualTo("admin");
            assertThat(basic.password()).isEqualTo("secret");
        }

        @Test
        @DisplayName("should return Basic with empty password when only user provided")
        void shouldReturnBasicWithEmptyPasswordWhenNull() {
            var result = ResolvedAuth.resolve(null, null, "admin", null);

            assertThat(result).isInstanceOf(ResolvedAuth.Basic.class);
            var basic = (ResolvedAuth.Basic) result;
            assertThat(basic.userName()).isEqualTo("admin");
            assertThat(basic.password()).isEmpty();
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        @DisplayName("should return None when user is blank or null")
        void shouldReturnNoneWhenUserBlank(String user) {
            var result = ResolvedAuth.resolve(null, null, user, "pass");
            assertThat(result).isInstanceOf(ResolvedAuth.None.class);
        }
    }

    @Nested
    @DisplayName("Record equality")
    class RecordEquality {

        @Test
        @DisplayName("None instances should be equal")
        void noneInstancesShouldBeEqual() {
            assertThat(new ResolvedAuth.None()).isEqualTo(new ResolvedAuth.None());
        }

        @Test
        @DisplayName("Basic instances with same fields should be equal")
        void basicInstancesShouldBeEqual() {
            assertThat(new ResolvedAuth.Basic("u", "p")).isEqualTo(new ResolvedAuth.Basic("u", "p"));
        }

        @Test
        @DisplayName("ApiKey instances with same fields should be equal")
        void apiKeyInstancesShouldBeEqual() {
            assertThat(new ResolvedAuth.ApiKey("id", "key")).isEqualTo(new ResolvedAuth.ApiKey("id", "key"));
        }

        @Test
        @DisplayName("Bearer instances with same token should be equal")
        void bearerInstancesShouldBeEqual() {
            assertThat(new ResolvedAuth.Bearer("t")).isEqualTo(new ResolvedAuth.Bearer("t"));
        }
    }
}
