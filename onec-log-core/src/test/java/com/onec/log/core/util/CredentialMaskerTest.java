package com.onec.log.core.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialMaskerTest {

    @Test
    void masksPasswordConnectionStringParam() {
        String masked = CredentialMasker.mask("jdbc:ch://host:8123/db?Password=s3cret;User=admin");
        assertThat(masked).doesNotContain("s3cret").contains("Password=***").contains("User=admin");
    }

    @Test
    void masksApiKeyAndTokenCaseInsensitive() {
        assertThat(CredentialMasker.mask("api_key=ABC123&x=1")).doesNotContain("ABC123").contains("api_key=***");
        assertThat(CredentialMasker.mask("Bearer_Token=xyz")).doesNotContain("xyz").contains("Bearer_Token=***");
        assertThat(CredentialMasker.mask("trust_store_password=p12pass;")).doesNotContain("p12pass");
    }

    @Test
    void masksUnderscoreSeparatedOAuthSecrets() {
        // Regression: a leading \b never fired between '_' and the key, so these stayed unmasked.
        assertThat(CredentialMasker.mask("client_secret=oauthsecret;grant_type=client_credentials"))
                .doesNotContain("oauthsecret").contains("client_secret=***").contains("grant_type=client_credentials");
        assertThat(CredentialMasker.mask("access_token=at_xyz&scope=read"))
                .doesNotContain("at_xyz").contains("access_token=***").contains("scope=read");
        assertThat(CredentialMasker.mask("refresh_token=rt_abc"))
                .doesNotContain("rt_abc").contains("refresh_token=***");
        assertThat(CredentialMasker.mask("Bearer=tok123")).doesNotContain("tok123").contains("Bearer=***");
    }

    @Test
    void leavesMidWordSecretLikeTokensUntouched() {
        // Conservative: 'secret' preceded by a letter (not a separator) is not a credential key.
        assertThat(CredentialMasker.mask("notasecret=harmless")).isEqualTo("notasecret=harmless");
    }

    @Test
    void masksUrlUserInfoPassword() {
        String masked = CredentialMasker.mask("https://user:topsecret@logs.example.com/push");
        assertThat(masked).isEqualTo("https://user:***@logs.example.com/push");
    }

    /**
     * Red without the fix on {@code CredentialMasker.URL_USERINFO}: the username segment used
     * {@code +}, so an empty username (a valid RFC 3986 form, standard for Redis/RabbitMQ URLs)
     * did not match and the password reached the log verbatim.
     */
    @Test
    void masksUrlUserInfoPasswordWithEmptyUsername() {
        String masked = CredentialMasker.mask("redis://:topsecret@cache.example.com:6379");
        assertThat(masked).doesNotContain("topsecret").isEqualTo("redis://:***@cache.example.com:6379");
    }

    /** Guards the widened pattern: {@code host:port} without user-info must stay untouched. */
    @Test
    void leavesHostPortUrlUntouched() {
        String url = "http://loki:3100/loki/api/v1/push";
        assertThat(CredentialMasker.mask(url)).isEqualTo(url);
    }

    @Test
    void leavesNonSecretTextUntouched() {
        String url = "https://logs.example.com:9200/_bulk?refresh=true";
        assertThat(CredentialMasker.mask(url)).isEqualTo(url);
    }

    @Test
    void masksAuthorizationHeaderWithScheme() {
        assertThat(CredentialMasker.mask("Header Authorization: Bearer eyJhbGciOi.secret.sig failed"))
                .doesNotContain("eyJhbGciOi")
                .contains("Authorization: Bearer ***");
        assertThat(CredentialMasker.mask("authorization: Basic dXNlcjpwYXNz, status=401"))
                .doesNotContain("dXNlcjpwYXNz")
                .contains("authorization: Basic ***");
        assertThat(CredentialMasker.mask("Authorization: ApiKey key_12345;"))
                .doesNotContain("key_12345")
                .contains("Authorization: ApiKey ***");
    }

    @Test
    void leavesAuthorizationProseUntouched() {
        String text = "ClickHouse returned HTTP 403 (authentication/authorization)";
        assertThat(CredentialMasker.mask(text)).isEqualTo(text);
    }

    @Test
    void masksJsonSecretFields() {
        String json = "{\"username\":\"admin\",\"password\":\"p@ss\\\"123\",\"apiKey\":\"k_abc\","
                + "\"truststorePassword\":\"ts_pass\",\"client_secret\":\"cs_1\",\"accessToken\":\"at_9\","
                + "\"notasecret\":\"harmless\"}";
        String masked = CredentialMasker.mask(json);

        assertThat(masked)
                .doesNotContain("p@ss", "k_abc", "ts_pass", "cs_1", "at_9")
                .contains("\"username\":\"admin\"")
                .contains("\"password\":\"***\"")
                .contains("\"apiKey\":\"***\"")
                .contains("\"truststorePassword\":\"***\"")
                .contains("\"client_secret\":\"***\"")
                .contains("\"accessToken\":\"***\"")
                .contains("\"notasecret\":\"harmless\"");
    }

    @Test
    void leavesFreeFormPasswordProseUntouched() {
        String text = "Invalid password: must be at least 4 characters";
        assertThat(CredentialMasker.mask(text)).isEqualTo(text);
    }

    @Test
    void handlesNullAndEmpty() {
        assertThat(CredentialMasker.mask(null)).isNull();
        assertThat(CredentialMasker.mask("")).isEmpty();
    }
}
