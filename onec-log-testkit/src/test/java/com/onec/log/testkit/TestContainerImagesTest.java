package com.onec.log.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("TestContainerImages")
class TestContainerImagesTest {

    private static final String PROXY_HUB = "testcontainers.nexus.docker.hub";
    private static final String PROXY_ELASTIC = "testcontainers.nexus.docker.elastic";

    @Test
    @DisplayName("should stay aligned with smoke-test and dev compose backend image tags")
    void shouldStayAlignedWithComposeFiles() throws IOException {
        Path repoRoot = resolveRepoRoot();
        String smokeCompose = Files.readString(repoRoot.resolve("smoke-test/compose.smoke-test.yaml"));
        String devCompose = Files.readString(repoRoot.resolve("dev/compose.dev.yaml"));

        Map<String, DockerImageName> images = new LinkedHashMap<>();
        images.put("clickhouse/clickhouse-server", TestContainerImages.clickhouse());
        images.put("elasticsearch/elasticsearch", TestContainerImages.elasticsearch());
        images.put("opensearchproject/opensearch", TestContainerImages.opensearch());
        images.put("logstash/logstash", TestContainerImages.logstash());
        images.put("grafana/loki", TestContainerImages.loki());
        images.put("grafana/alloy", TestContainerImages.alloy());
        images.put("victoriametrics/victoria-logs", TestContainerImages.victorialogs());

        assertEquals(TestContainerImages.elasticsearch().getVersionPart(),
                TestContainerImages.elasticsearchFailover().getVersionPart(),
                "elasticsearchFailover() must use the same tag as elasticsearch()");

        for (Map.Entry<String, DockerImageName> entry : images.entrySet()) {
            String repoPath = entry.getKey();
            String testkitTag = entry.getValue().getVersionPart();
            assertEquals(extractTag(smokeCompose, repoPath), testkitTag,
                    "Tag mismatch with smoke-test/compose.smoke-test.yaml for " + repoPath);
            assertEquals(extractTag(devCompose, repoPath), testkitTag,
                    "Tag mismatch with dev/compose.dev.yaml for " + repoPath);
        }
    }

    @Test
    @DisplayName("should apply proxy system properties when configured")
    void shouldApplyProxySystemProperties() {
        String prevHub = System.getProperty(PROXY_HUB);
        String prevElastic = System.getProperty(PROXY_ELASTIC);
        try {
            System.setProperty(PROXY_HUB, "harbor.example.local/dockerhub");
            System.setProperty(PROXY_ELASTIC, "harbor.example.local/elastic");

            DockerImageName ch = TestContainerImages.clickhouse();
            assertEquals("harbor.example.local/dockerhub/clickhouse/clickhouse-server:25.8",
                    ch.asCanonicalNameString());

            DockerImageName es = TestContainerImages.elasticsearch();
            assertEquals("harbor.example.local/elastic/elasticsearch/elasticsearch:9.3.1",
                    es.asCanonicalNameString());
            assertTrue(es.isCompatibleWith(DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch")));

            DockerImageName os = TestContainerImages.opensearch();
            assertEquals("harbor.example.local/dockerhub/opensearchproject/opensearch:3.5.0",
                    os.asCanonicalNameString());
            assertTrue(os.isCompatibleWith(DockerImageName.parse("opensearchproject/opensearch")));
        } finally {
            restoreProperty(PROXY_HUB, prevHub);
            restoreProperty(PROXY_ELASTIC, prevElastic);
        }
    }

    private static Path resolveRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        if (Files.exists(current.resolve("smoke-test/compose.smoke-test.yaml"))) {
            return current;
        }
        Path parent = current.getParent();
        if (parent != null && Files.exists(parent.resolve("smoke-test/compose.smoke-test.yaml"))) {
            return parent;
        }
        throw new IllegalStateException("Could not locate repository root from " + current);
    }

    private static String extractTag(String composeContent, String repoPath) {
        Pattern pattern = Pattern.compile("image:\\s+\\S*" + Pattern.quote(repoPath) + ":(\\S+)");
        Matcher matcher = pattern.matcher(composeContent);
        assertTrue(matcher.find(), "Image " + repoPath + " not found in compose file");
        return matcher.group(1);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
