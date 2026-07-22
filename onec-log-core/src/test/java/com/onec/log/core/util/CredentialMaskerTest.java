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

    @Test
    void leavesNonSecretTextUntouched() {
        String url = "https://logs.example.com:9200/_bulk?refresh=true";
        assertThat(CredentialMasker.mask(url)).isEqualTo(url);
    }

    @Test
    void handlesNullAndEmpty() {
        assertThat(CredentialMasker.mask(null)).isNull();
        assertThat(CredentialMasker.mask("")).isEmpty();
    }
}
