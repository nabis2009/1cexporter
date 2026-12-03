package com.onec.log.starter;

import com.onec.log.exporter.metrics.ExportMetrics;
import com.onec.log.exporter.spill.SpillTempFileSweeper;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.NoneStorageFactory;
import com.onec.log.manager.StorageFactory;
import com.onec.log.parser.reader.ParserMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;

class OnecLogAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OnecLogAutoConfiguration.class))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @TempDir
    Path tempDir;

    @Test
    void propertiesAreAutoConfigured() {
        this.contextRunner.run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.isEnabled()).isTrue();
            assertThat(properties.getReadingTimeout()).isEqualTo(5);
            assertThat(context).hasSingleBean(ExportersManager.class);
            assertThat(context.getBean(StorageFactory.class)).isInstanceOf(NoneStorageFactory.class);
        });
    }

    @Test
    void autoConfigurationIsDisabledWhenPropertyIsFalse() {
        this.contextRunner.withPropertyValues("onec.log.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(OnecLogProperties.class));
    }

    @Test
    void propertiesAreConfiguredWithCustomValues() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clickhouse.enabled=true",
                "onec.log.reading-timeout=10",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getClickhouse().getUrl()).isEqualTo("jdbc:clickhouse://localhost:8123/default");
            assertThat(properties.getClickhouse().isEnabled()).isTrue();
            assertThat(properties.getReadingTimeout()).isEqualTo(10);
        });
    }

    @Test
    void exportersManagerIsAutoConfigured() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
             "onec.log.clickhouse.enabled=true",
             "onec.log.clickhouse.url=jdbc:clickhouse://non-existent-host:8123/default",
             "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(ExportersManager.class);
        });
    }

    @Test
    void elasticsearchConfigurationIsApplied() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.elasticsearch.enabled=true",
                "onec.log.elasticsearch.url=http://localhost:9200",
                "onec.log.elasticsearch.separation=D",
                "onec.log.elasticsearch.maximum-retries=5",
                "onec.log.elasticsearch.max-retry-timeout-sec=60",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getElasticsearch().isEnabled()).isTrue();
            assertThat(properties.getElasticsearch().getUrl()).isEqualTo("http://localhost:9200");
            assertThat(properties.getElasticsearch().getSeparation()).isEqualTo("D");
            assertThat(properties.getElasticsearch().getMaximumRetries()).isEqualTo(5);
            assertThat(properties.getElasticsearch().getMaxRetryTimeoutSec()).isEqualTo(60);
        });
    }

    @Test
    void configurationBeanIsCreated() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.portion=5000",
                "onec.log.writing-max-dop=4",
                "onec.log.collected-factor=3",
                "onec.log.load-archive=true",
                "onec.log.reading-timeout=5",
                "onec.log.exporter.restart-delay-sec=7",
                "onec.log.exporter.max-restart-delay-sec=120",
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(Configuration.class);
            Configuration config = context.getBean(Configuration.class);
            assertThat(config.getPortion()).isEqualTo(5000);
            assertThat(config.getWritingMaxDop()).isEqualTo(4);
            assertThat(config.getCollectedFactor()).isEqualTo(3);
            assertThat(config.isLoadArchive()).isTrue();
            assertThat(config.getReadingTimeout()).isEqualTo(5);
            assertThat(config.getRestartDelaySec()).isEqualTo(7);
            assertThat(config.getMaxRestartDelaySec()).isEqualTo(120);
        });
    }

    @Test
    void noScheduledExecutorServiceBean() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).doesNotHaveBean(ScheduledExecutorService.class);
        });
    }

    @Test
    void storageExecutorServiceBeanIsCreated() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasBean("storageExecutorService");
            ExecutorService executor = (ExecutorService) context.getBean("storageExecutorService");
            assertThat(executor).isNotNull();
        });
    }

    @Test
    void exportMetricsBeanIsCreatedWhenMeterRegistryAvailable() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(ExportMetrics.class);
        });
    }

    @Test
    void exportMetricsBeanIsNotCreatedWithoutMeterRegistry() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OnecLogAutoConfiguration.class))
                .withPropertyValues(
                        "onec.log.clickhouse.enabled=true",
                        "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                        "onec.log.clst-folders[0].folder=" + tempDir.toString()
                )
                .run(context -> {
                    assertThat(context).doesNotHaveBean(ExportMetrics.class);
                    assertThat(context).doesNotHaveBean(ParserMetrics.class);
                });
    }

    /**
     * Автоконфигурация регистрирует гейдж отказов: без него алерт {@code OnecLogExportersFailing}
     * не находит ряда вовсе (#86).
     *
     * <p>Только регистрация. Значение здесь не утверждается: отказов в контексте нет, и ноль гейджа
     * не отличил бы поставщика из менеджера от подставленной константы. Что гейдж читает именно
     * менеджер, доказывает шов {@code ExporterFailureCountIntegrationTest} в сервере.
     */
    @Test
    void failingExportersGaugeIsRegistered() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> assertThat(context.getBean(MeterRegistry.class)
                        .find("onec.log.manager.exporters.failing").gauge())
                .as("гейдж отказов обязан быть зарегистрирован")
                .isNotNull());
    }

    @Test
    void parserMetricsBeanIsCreatedWhenMeterRegistryAvailable() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasSingleBean(ParserMetrics.class);
            assertThat(context.getBean(ParserMetrics.class)).isInstanceOf(MicrometerParserMetrics.class);
        });
    }

    @Test
    void clickHouseStorageFactoryBeanIsCreated() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasBean("clickHouseStorageFactory");
            StorageFactory factory = context.getBean(StorageFactory.class);
            assertThat(factory).isInstanceOf(ClickHouseStorageFactoryBean.class);
        });
    }

    @Test
    void elasticSearchStorageFactoryBeanIsCreated() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.elasticsearch.enabled=true",
                "onec.log.elasticsearch.url=http://localhost:9200",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasBean("elasticSearchStorageFactory");
            StorageFactory factory = context.getBean(StorageFactory.class);
            assertThat(factory).isInstanceOf(ElasticSearchStorageFactoryBean.class);
        });
    }

    @Test
    void fallbackStorageFactoryWithoutEnabledStorage() {
        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=false",
                "onec.log.elasticsearch.enabled=false"
        ).run(context -> {
            assertThat(context).hasBean("noneStorageFactory");
            assertThat(context.getBean(StorageFactory.class)).isInstanceOf(NoneStorageFactory.class);
            assertThat(context).hasSingleBean(ExportersManager.class);
        });
    }

    @Test
    void defaultPropertyValues() {
        this.contextRunner.run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getPortion()).isEqualTo(1000);
            assertThat(properties.getWritingMaxDop()).isEqualTo(1);
            assertThat(properties.getCollectedFactor()).isEqualTo(2);
            assertThat(properties.isLoadArchive()).isFalse();
            assertThat(properties.getReadingTimeout()).isEqualTo(5);
            assertThat(properties.getClickhouse().isEnabled()).isFalse();
            assertThat(properties.getElasticsearch().isEnabled()).isFalse();
        });
    }

    @Test
    void clickHouseCredentialsAreApplied() {
        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.clickhouse.username=admin",
                "onec.log.clickhouse.password=secret123",
                "onec.log.clickhouse.max-concurrent-writes=100"
        ).run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getClickhouse().getUsername()).isEqualTo("admin");
            assertThat(properties.getClickhouse().getPassword()).isEqualTo("secret123");
            assertThat(properties.getClickhouse().getMaxConcurrentWrites()).isEqualTo(100);
        });
    }

    @Test
    void elasticsearchCredentialsAreApplied() {
        this.contextRunner.withPropertyValues(
                "onec.log.elasticsearch.url=http://localhost:9200",
                "onec.log.elasticsearch.username=elastic",
                "onec.log.elasticsearch.password=changeme"
        ).run(context -> {
            assertThat(context).hasSingleBean(OnecLogProperties.class);
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getElasticsearch().getUsername()).isEqualTo("elastic");
            assertThat(properties.getElasticsearch().getPassword()).isEqualTo("changeme");
        });
    }

    @Test
    void bothStorageFactoriesCanBeEnabledAndClickHouseIsResolvedByType() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.clickhouse.enabled=true",
                "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default",
                "onec.log.elasticsearch.enabled=true",
                "onec.log.elasticsearch.url=http://localhost:9200",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasBean("clickHouseStorageFactory");
            assertThat(context).hasBean("elasticSearchStorageFactory");
            // Since ADR-0003 the primary bean is exportStorageFactory, not clickHouseStorageFactory;
            // what must not change is the class this resolves to.
            StorageFactory resolvedByType = context.getBean(StorageFactory.class);
            assertThat(resolvedByType).isInstanceOf(ClickHouseStorageFactoryBean.class);
            assertThat(context).hasSingleBean(ExportersManager.class);
        });
    }

    @Test
    void parserLgfCachePropertiesPropagateToConfiguration() throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        this.contextRunner.withPropertyValues(
                "onec.log.parser.lgf-cache-max-size=50000",
                "onec.log.parser.lgf-cache-ttl-sec=7200",
                "onec.log.clst-folders[0].folder=" + tempDir.toString()
        ).run(context -> {
            assertThat(context).hasNotFailed();
            OnecLogProperties properties = context.getBean(OnecLogProperties.class);
            assertThat(properties.getParser().getLgfCacheMaxSize()).isEqualTo(50_000);
            assertThat(properties.getParser().getLgfCacheTtlSec()).isEqualTo(7_200);

            Configuration config = context.getBean(Configuration.class);
            assertThat(config.getLgfCacheMaxSize()).isEqualTo(50_000);
            assertThat(config.getLgfCacheTtlSec()).isEqualTo(7_200);
        });
    }

    @Test
    void spillTempFileSweeperIsRegisteredWhenSpillEnabledAndSweepsAbandonedTempFiles() throws IOException {
        Path spillRoot = tempDir.resolve("spill-root");
        Path abandoned = Files.createDirectories(spillRoot.resolve("clickhouse/removed-0123456789abcdef"));
        long oldTs = System.currentTimeMillis() - java.util.concurrent.TimeUnit.HOURS.toMillis(25);
        Path expiredTmp = Files.write(abandoned.resolve("spill-" + oldTs + "-1.jsonl.tmp"), new byte[64]);
        Path undelivered = Files.writeString(abandoned.resolve("spill-" + oldTs + "-2.jsonl"), "{}\n");

        this.contextRunner.withPropertyValues(
                "onec.log.spill.enabled=true",
                "onec.log.spill.directory=" + spillRoot
        ).run(context -> {
            assertThat(context).hasSingleBean(SpillTempFileSweeper.class);
            SpillTempFileSweeper sweeper = context.getBean(SpillTempFileSweeper.class);
            sweeper.sweep();
            assertThat(expiredTmp).doesNotExist();
            assertThat(undelivered).exists();
        });
    }

    @Test
    void spillTempFileSweeperIsNotRegisteredWhenSpillDisabled() {
        this.contextRunner.withPropertyValues("onec.log.spill.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(SpillTempFileSweeper.class));
    }
}