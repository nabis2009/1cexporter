package com.onec.log.server.dto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StorageDtoToStringTest {

    @Test
    void toStringMasksPasswordWhenSet() {
        var dto = StorageDto.builder()
                .type("CLICKHOUSE")
                .name("test")
                .url("http://localhost:8123")
                .password("secret123")
                .build();

        String result = dto.toString();

        assertThat(result).doesNotContain("secret123").contains("password=***");
    }

    @Test
    void toStringMasksApiKeyWhenSet() {
        var dto = StorageDto.builder()
                .type("ELASTICSEARCH")
                .name("test")
                .url("http://localhost:9200")
                .apiKey("my-api-key-value")
                .build();

        String result = dto.toString();

        assertThat(result).doesNotContain("my-api-key-value").contains("apiKey=***");
    }

    @Test
    void toStringShowsNullForAbsentSecrets() {
        var dto = StorageDto.builder()
                .type("CLICKHOUSE")
                .name("test")
                .url("http://localhost:8123")
                .build();

        String result = dto.toString();

        assertThat(result).contains("password=null").contains("apiKey=null");
    }

    @Test
    void toStringMasksBothPasswordAndApiKey() {
        var dto = StorageDto.builder()
                .type("OPENSEARCH")
                .name("test")
                .url("https://localhost:9200")
                .password("p@ssw0rd!")
                .apiKey("ak_1234567890abcdef")
                .build();

        String result = dto.toString();

        assertThat(result)
                .doesNotContain("p@ssw0rd!")
                .doesNotContain("ak_1234567890abcdef")
                .contains("password=***")
                .contains("apiKey=***");
    }

    @Test
    void toStringIncludesNonSensitiveFields() {
        var dto = StorageDto.builder()
                .id("ch-abc12345")
                .type("CLICKHOUSE")
                .name("production-ch")
                .url("http://localhost:8123")
                .username("default")
                .password("secret")
                .sslEnabled(true)
                .status("CONNECTED")
                .build();

        String result = dto.toString();

        assertThat(result)
                .contains("id=ch-abc12345")
                .contains("type=CLICKHOUSE")
                .contains("name=production-ch")
                .contains("url=http://localhost:8123")
                .contains("username=default")
                .contains("sslEnabled=true")
                .contains("status=CONNECTED")
                .startsWith("StorageDto(")
                .endsWith(")");
    }
}
