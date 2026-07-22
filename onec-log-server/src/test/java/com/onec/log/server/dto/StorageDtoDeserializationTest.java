package com.onec.log.server.dto;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class StorageDtoDeserializationTest {

    private final JsonMapper objectMapper = JsonMapper.builder().build();

    @Test
    void deserializeFileStorageFromFrontend() {
        String json = """
                {
                  "type": "file",
                  "name": "Тест файл",
                  "url": "",
                  "username": "",
                  "password": "",
                  "sslEnabled": false,
                  "certPath": "",
                  "keyPath": "",
                  "truststorePath": "",
                  "outputDirectory": "/var/lib/1cexporter/export",
                  "fileFormat": "json",
                  "maxFileSizeMb": 100,
                  "rotationEnabled": true
                }
                """;

        StorageDto dto = objectMapper.readValue(json, StorageDto.class);

        assertThat(dto.getType()).isEqualTo("file");
        assertThat(dto.getName()).isEqualTo("Тест файл");
        assertThat(dto.getOutputDirectory()).isEqualTo("/var/lib/1cexporter/export");
        assertThat(dto.getFileFormat()).isEqualTo("json");
        assertThat(dto.getMaxFileSizeMb()).isEqualTo(100L);
        assertThat(dto.getRotationEnabled()).isTrue();
    }

    @Test
    void deserializeClickhouseStorageFromFrontend() {
        String json = """
                {
                  "type": "clickhouse",
                  "name": "Test CH",
                  "url": "jdbc:clickhouse://localhost:8123/default",
                  "username": "default",
                  "password": "secret",
                  "sslEnabled": false,
                  "certPath": "",
                  "keyPath": "",
                  "truststorePath": ""
                }
                """;

        StorageDto dto = objectMapper.readValue(json, StorageDto.class);

        assertThat(dto.getType()).isEqualTo("clickhouse");
        assertThat(dto.getUrl()).isEqualTo("jdbc:clickhouse://localhost:8123/default");
    }
}
