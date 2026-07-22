package com.onec.log.exporter.elasticsearch;

import com.onec.log.core.util.ObjectMapperFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Validates the Elasticsearch index template resource carries the {@code ru_msg} Russian analyzer (task 5.3):
 * the template parses as JSON, defines the custom analyzer + stop/stemmer filters, and applies it to the
 * free-text fields ({@code data}/{@code comment}/{@code dataPresentation}) and the {@code metadata}
 * multi-field. Container-free (the OS counterpart is exercised by the OpenSearch E2E that creates the template).
 */
class ElasticSearchIndexTemplateTest {

    private static final JsonMapper MAPPER = ObjectMapperFactory.createDefault();

    private JsonNode loadFormattedTemplate() throws Exception {
        try (InputStream is = ElasticSearchStorage.class.getClassLoader()
                .getResourceAsStream("elasticsearch/index-template.json")) {
            assertThat(is).as("template resource must exist").isNotNull();
            String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            // Mirrors ElasticSearchStorage: format(index, refreshInterval).
            String json = raw.formatted("test-index", "30s");
            return MAPPER.readTree(json); // throws if invalid JSON
        }
    }

    @Test
    void templateDefinesRuMsgAnalyzerAndFilters() throws Exception {
        JsonNode analysis = loadFormattedTemplate().path("template").path("settings").path("analysis");

        JsonNode ruMsg = analysis.path("analyzer").path("ru_msg");
        assertThat(ruMsg.path("type").asString()).isEqualTo("custom");
        assertThat(ruMsg.path("tokenizer").asString()).isEqualTo("standard");
        assertThat(ruMsg.path("filter").toString()).contains("lowercase", "ru_stop", "ru_stemmer");

        assertThat(analysis.path("filter").path("ru_stop").path("type").asString()).isEqualTo("stop");
        assertThat(analysis.path("filter").path("ru_stemmer").path("language").asString()).isEqualTo("russian");
    }

    @Test
    void ruMsgAnalyzerAppliedToFreeTextFields() throws Exception {
        JsonNode props = loadFormattedTemplate().path("template").path("mappings").path("properties");

        for (String field : new String[]{"data", "comment", "dataPresentation"}) {
            assertThat(props.path(field).path("type").asString()).as(field + " type").isEqualTo("text");
            assertThat(props.path(field).path("analyzer").asString()).as(field + " analyzer").isEqualTo("ru_msg");
        }
    }

    @Test
    void metadataIsKeywordWithAnalyzedTextSubfield() throws Exception {
        JsonNode metadata = loadFormattedTemplate().path("template").path("mappings")
                .path("properties").path("metadata");

        assertThat(metadata.path("type").asString()).isEqualTo("keyword");
        assertThat(metadata.path("fields").path("text").path("type").asString()).isEqualTo("text");
        assertThat(metadata.path("fields").path("text").path("analyzer").asString()).isEqualTo("ru_msg");
    }
}
