package com.onec.log.starter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class OnecLogPropertiesValidationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OnecLogAutoConfiguration.class));

    @ParameterizedTest(name = "portion={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-100"
    })
    void portionMustBeAtLeastOne(String portion) {
        this.contextRunner
                .withPropertyValues("onec.log.portion=" + portion)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("portion must be at least 1");
                });
    }

    @ParameterizedTest(name = "spill.closeDrainTimeoutMs={0} should fail validation")
    @CsvSource({
            "-1",
            "-2000"
    })
    void closeDrainTimeoutMustBeNonNegative(String closeDrainTimeoutMs) {
        this.contextRunner
                .withPropertyValues("onec.log.spill.close-drain-timeout-ms=" + closeDrainTimeoutMs)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("closeDrainTimeoutMs must be non-negative");
                });
    }

    @ParameterizedTest(name = "writingMaxDop={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-50"
    })
    void writingMaxDopMustBeAtLeastOne(String writingMaxDop) {
        this.contextRunner
                .withPropertyValues("onec.log.writing-max-dop=" + writingMaxDop)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("writingMaxDop must be at least 1");
                });
    }

    @ParameterizedTest(name = "collectedFactor={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-10"
    })
    void collectedFactorMustBeAtLeastOne(String collectedFactor) {
        this.contextRunner
                .withPropertyValues("onec.log.collected-factor=" + collectedFactor)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("collectedFactor must be at least 1");
                });
    }

    @ParameterizedTest(name = "readingTimeout={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-100"
    })
    void readingTimeoutMustBeAtLeastOne(String readingTimeout) {
        this.contextRunner
                .withPropertyValues("onec.log.reading-timeout=" + readingTimeout)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("readingTimeout must be at least 1");
                });
    }

    @Test
    void readingTimeoutOneIsValid() {
        this.contextRunner
                .withPropertyValues("onec.log.reading-timeout=1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getReadingTimeout()).isEqualTo(1);
                });
    }

    @ParameterizedTest(name = "maxConcurrentWrites={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-25"
    })
    void clickHouseMaxConcurrentWritesMustBeAtLeastOne(String maxConcurrentWrites) {
        this.contextRunner
                .withPropertyValues("onec.log.clickhouse.max-concurrent-writes=" + maxConcurrentWrites)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("maxConcurrentWrites must be at least 1");
                });
    }

    @ParameterizedTest(name = "maximumRetries={0} should fail validation")
    @CsvSource({
            "-1",
            "-10"
    })
    void elasticsearchMaximumRetriesMustBeNonNegative(String maximumRetries) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.maximum-retries=" + maximumRetries)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("maximumRetries must be non-negative");
                });
    }

    @Test
    void elasticsearchMaximumRetriesZeroIsValid() {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.maximum-retries=0")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getElasticsearch().getMaximumRetries()).isZero();
                });
    }

    @ParameterizedTest(name = "maxRetryTimeoutSec={0} should fail validation")
    @CsvSource({
            "0",
            "-1",
            "-30"
    })
    void elasticsearchMaxRetryTimeoutSecMustBeAtLeastOne(String maxRetryTimeoutSec) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.max-retry-timeout-sec=" + maxRetryTimeoutSec)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("maxRetryTimeoutSec must be at least 1");
                });
    }

    @ParameterizedTest(name = "elasticsearch separation={0} should fail validation")
    @CsvSource({
            "X",
            "h",
            "d",
            "m",
            "HD",
            "1"
    })
    void elasticsearchSeparationMustBeHDM(String separation) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.separation=" + separation)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("separation must be one of");
                });
    }

    @ParameterizedTest(name = "elasticsearch separation={0} should pass validation")
    @CsvSource({"H", "D", "M"})
    void elasticsearchValidSeparation(String separation) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.separation=" + separation)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getElasticsearch().getSeparation()).isEqualTo(separation);
                });
    }

    @ParameterizedTest(name = "opensearch separation={0} should fail validation")
    @CsvSource({
            "X",
            "h",
            "HD",
            "1"
    })
    void opensearchSeparationMustBeHDM(String separation) {
        this.contextRunner
                .withPropertyValues("onec.log.opensearch.separation=" + separation)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("separation must be one of");
                });
    }

    @Test
    void elasticsearchEmptySeparationPassesValidation() {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.separation=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getElasticsearch().getSeparation()).isEmpty();
                });
    }

    @Test
    void opensearchEmptySeparationPassesValidation() {
        this.contextRunner
                .withPropertyValues("onec.log.opensearch.separation=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getOpensearch().getSeparation()).isEmpty();
                });
    }

    @ParameterizedTest(name = "elasticsearch refreshInterval={0} should pass validation")
    @CsvSource({"30s", "1m", "500ms", "2h", "-1"})
    void elasticsearchValidRefreshInterval(String value) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.refresh-interval=" + value)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getElasticsearch().getRefreshInterval()).isEqualTo(value);
                });
    }

    @ParameterizedTest(name = "elasticsearch refreshInterval={0} should fail validation")
    @CsvSource({"abc", "30", "-2", "1minute"})
    void elasticsearchInvalidRefreshInterval(String value) {
        this.contextRunner
                .withPropertyValues("onec.log.elasticsearch.refresh-interval=" + value)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("refreshInterval");
                });
    }

    @ParameterizedTest(name = "opensearch refreshInterval={0} should fail validation")
    @CsvSource({"abc", "30", "1minute", "-2"})
    void opensearchInvalidRefreshInterval(String value) {
        this.contextRunner
                .withPropertyValues("onec.log.opensearch.refresh-interval=" + value)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("refreshInterval");
                });
    }

    @ParameterizedTest(name = "logstash separation={0} should fail validation")
    @CsvSource({
            "X",
            "h",
            "HD",
            "1"
    })
    void logstashSeparationMustBeHDM(String separation) {
        this.contextRunner
                .withPropertyValues("onec.log.logstash.separation=" + separation)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("separation must be one of");
                });
    }

    @ParameterizedTest(name = "storagesFile={0} should fail validation (path traversal)")
    @CsvSource({
            "../../etc/passwd",
            "../secret.json",
            "data/../../../etc/shadow",
            "some/../../outside"
    })
    void storagesFileMustNotContainPathTraversal(String storagesFile) {
        this.contextRunner
                .withPropertyValues("onec.log.server.storages-file=" + storagesFile)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("path traversal");
                });
    }

    @ParameterizedTest(name = "storagesFile={0} should pass validation")
    @CsvSource({
            "storages.json",
            "config/storages.json",
            "/opt/app/storages.json",
            "data/config/storages.json"
    })
    void storagesFileValidPathsShouldPass(String storagesFile) {
        this.contextRunner
                .withPropertyValues("onec.log.server.storages-file=" + storagesFile)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getServer().getStoragesFile()).isEqualTo(storagesFile);
                });
    }

    @ParameterizedTest(name = "timeZone={0} should fail validation")
    @CsvSource({
            "Invalid/Zone",
            "NotATimeZone",
            "Europe",
            "123",
            "GMT+99"
    })
    void timeZoneMustBeValidZoneId(String timeZone) {
        this.contextRunner
                .withPropertyValues("onec.log.time-zone=" + timeZone)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("must be a valid timezone identifier");
                });
    }

    @ParameterizedTest(name = "timeZone={0} should pass validation")
    @CsvSource({
            "Europe/Moscow",
            "UTC",
            "America/New_York",
            "+03:00",
            "GMT",
            "Asia/Tokyo"
    })
    void timeZoneValidValuesShouldPass(String timeZone) {
        this.contextRunner
                .withPropertyValues("onec.log.time-zone=" + timeZone)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getTimeZone()).isEqualTo(timeZone);
                });
    }

    @Test
    void timeZoneEmptyStringShouldPassValidation() {
        this.contextRunner
                .withPropertyValues("onec.log.time-zone=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getTimeZone()).isEmpty();
                });
    }

    /** Потолок ниже базы сделал бы первую же паузу короче restart-delay-sec — это ошибка настройки. */
    @Test
    void maxRestartDelayBelowRestartDelayFailsValidation() {
        this.contextRunner
                .withPropertyValues(
                        "onec.log.exporter.restart-delay-sec=10",
                        "onec.log.exporter.max-restart-delay-sec=5")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("maxRestartDelaySec must not be less than restartDelaySec");
                });
    }

    /** Потолок, равный базе, — законный способ выключить рост паузы. */
    @Test
    void maxRestartDelayEqualToRestartDelayPassesValidation() {
        this.contextRunner
                .withPropertyValues(
                        "onec.log.exporter.restart-delay-sec=10",
                        "onec.log.exporter.max-restart-delay-sec=10")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getExporter().getMaxRestartDelaySec()).isEqualTo(10);
                });
    }

    @Test
    void validPropertiesPassValidation() {
        this.contextRunner
                .withPropertyValues(
                        "onec.log.portion=100",
                        "onec.log.writing-max-dop=2",
                        "onec.log.collected-factor=3",
                        "onec.log.reading-timeout=5",
                        "onec.log.clickhouse.max-concurrent-writes=10",
                        "onec.log.elasticsearch.maximum-retries=3",
                        "onec.log.elasticsearch.max-retry-timeout-sec=30"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OnecLogProperties props = context.getBean(OnecLogProperties.class);
                    assertThat(props.getPortion()).isEqualTo(100);
                    assertThat(props.getWritingMaxDop()).isEqualTo(2);
                    assertThat(props.getCollectedFactor()).isEqualTo(3);
                    assertThat(props.getReadingTimeout()).isEqualTo(5);
                    assertThat(props.getClickhouse().getMaxConcurrentWrites()).isEqualTo(10);
                    assertThat(props.getElasticsearch().getMaximumRetries()).isEqualTo(3);
                    assertThat(props.getElasticsearch().getMaxRetryTimeoutSec()).isEqualTo(30);
                });
    }

    @ParameterizedTest(name = "parser.lgfCacheMaxSize={0} should fail validation")
    @CsvSource({"0", "-1", "-100"})
    void lgfCacheMaxSizeMustBeAtLeastOne(String maxSize) {
        this.contextRunner
                .withPropertyValues("onec.log.parser.lgf-cache-max-size=" + maxSize)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("lgfCacheMaxSize must be at least 1");
                });
    }

    @ParameterizedTest(name = "parser.lgfCacheTtlSec={0} should fail validation")
    @CsvSource({"0", "-1", "-60"})
    void lgfCacheTtlSecMustBeAtLeastOne(String ttlSec) {
        this.contextRunner
                .withPropertyValues("onec.log.parser.lgf-cache-ttl-sec=" + ttlSec)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("lgfCacheTtlSec must be at least 1");
                });
    }
}
