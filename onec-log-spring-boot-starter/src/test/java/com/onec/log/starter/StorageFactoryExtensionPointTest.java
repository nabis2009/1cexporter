package com.onec.log.starter;

import static com.onec.log.starter.ExportersManagerAutoConfiguration.EXPORT_STORAGE_FACTORY;

import com.onec.log.core.EventLogWriter;
import com.onec.log.core.StorageType;
import com.onec.log.manager.ActiveStorageProvider;
import com.onec.log.manager.DynamicStorageConfig;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.StorageFactory;

import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The extension point of {@code StorageFactory} as documented in docs/EXTENSION_POINTS.md.
 *
 * <p>The matrix in that document is the specification of the extension point, so all of its rows are
 * checked here rather than one representative row: a change that fixes one combination and silently
 * regresses another would otherwise stay green. See ADR-0003.
 *
 * <p>The invariants the design rests on are derived from the auto-configuration by reflection rather
 * than from lists kept here by hand — a ninth backend must be caught by them without anyone
 * remembering to extend this file.
 */
@ExtendWith(OutputCaptureExtension.class)
class StorageFactoryExtensionPointTest {

    private static final String MULTIPLE_BACKENDS_WARNING = "Multiple storage backends enabled";

    private static final String[] CLICKHOUSE = {
            "onec.log.clickhouse.enabled=true",
            "onec.log.clickhouse.url=jdbc:clickhouse://localhost:8123/default"};
    private static final String[] ELASTICSEARCH = {
            "onec.log.elasticsearch.enabled=true",
            "onec.log.elasticsearch.url=http://localhost:9200"};
    private static final String[] OPENSEARCH = {
            "onec.log.opensearch.enabled=true",
            "onec.log.opensearch.url=http://localhost:9201"};
    private static final String[] LOGSTASH = {
            "onec.log.logstash.enabled=true",
            "onec.log.logstash.url=tcp://localhost:5044"};
    private static final String[] LOKI = {
            "onec.log.loki.enabled=true",
            "onec.log.loki.url=http://localhost:3100"};
    private static final String[] ALLOY = {
            "onec.log.alloy.enabled=true",
            "onec.log.alloy.url=http://localhost:4318"};
    private static final String[] VICTORIALOGS = {
            "onec.log.victorialogs.enabled=true",
            "onec.log.victorialogs.url=http://localhost:9428"};

    @TempDir
    Path tempDir;

    static Stream<Arguments> documentedOverrides() {
        return Stream.of(
                Arguments.of("@Bean(\"exportStorageFactory\"), ClickHouse enabled", NamedFactoryConfiguration.class, true),
                Arguments.of("@Bean @Primary, ClickHouse enabled", UserPrimaryFactoryConfiguration.class, true),
                Arguments.of("@Bean @Primary, ClickHouse disabled", UserPrimaryFactoryConfiguration.class, false),
                Arguments.of("@Order(-100) without @Primary, ClickHouse enabled", UserOrderedFactoryConfiguration.class, true),
                Arguments.of("@Order(-100) without @Primary, ClickHouse disabled", UserOrderedFactoryConfiguration.class, false));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("documentedOverrides")
    void documentedOverrideIsUsedForExport(String row, Class<?> userConfiguration, boolean clickHouseEnabled)
            throws IOException {
        runner(clickHouseEnabled ? CLICKHOUSE : ELASTICSEARCH)
                .withUserConfiguration(userConfiguration)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    // The wiring, not the container: getBean(StorageFactory.class) resolves the primary
                    // on its own and would stay green even if exportersManager picked by @Order.
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isInstanceOf(UserStorageFactory.class);
                    assertThat(context.getBean(StorageFactory.class)).isInstanceOf(UserStorageFactory.class);
                });
    }

    /**
     * Both documented overrides at once — the one case where an override declared by the application
     * does not win. The named bean cannot be granted the primary flag without colliding with the
     * annotated one, so it stays inert, and docs/EXTENSION_POINTS.md promises the opposite for the
     * name. Saying so out loud is the only thing that keeps that promise honest.
     */
    @Test
    void namedFactoryLosingToAnApplicationPrimaryIsReported(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE)
                .withUserConfiguration(NamedFactoryConfiguration.class, UserPrimaryFactoryConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isSameAs(context.getBean("userStorageFactory"));
                });

        assertThat(output).contains("Bean 'exportStorageFactory' is declared by the application but is "
                + "not used for export: @Primary StorageFactory [userStorageFactory] outranks it")
                .contains("move its @Primary onto 'exportStorageFactory'");
    }

    /**
     * The criterion the post-processor uses to detect an application factory is "some other
     * {@code StorageFactory} definition is primary", so a ninth backend declared {@code @Primary} would
     * silently break every row of the matrix above. Read off the auto-configuration itself: a backend
     * that no test enables would still be caught.
     */
    @Test
    void noStarterFactoryMethodIsPrimaryExceptTheExportFactory() {
        List<String> primaryMethods = storageFactoryBeanMethods()
                .filter(method -> method.isAnnotationPresent(Primary.class))
                .map(StorageFactoryExtensionPointTest::beanNameOf)
                .toList();

        assertThat(primaryMethods).containsExactly(EXPORT_STORAGE_FACTORY);
    }

    /**
     * The same invariant one level down, on the {@code BeanDefinition}s of a running context: the flag
     * the post-processor moves is a definition attribute, and only a started context shows where it
     * ended up. Every per-backend factory of the auto-configuration is enabled here, so a ninth backend
     * makes this test fail until it is wired in — deliberately, since the matrix speaks for all of them.
     */
    @Test
    void exportStorageFactoryIsTheOnlyPrimaryDefinition() throws IOException {
        List<String> expectedFactoryBeans = Stream.concat(
                perBackendFactoryBeanNames().stream(), Stream.of(EXPORT_STORAGE_FACTORY)).toList();

        allBackendsRunner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeanNamesForType(StorageFactory.class))
                    .containsExactlyInAnyOrderElementsOf(expectedFactoryBeans);
            assertThat(primaryStorageFactoryDefinitions(context)).containsExactly(EXPORT_STORAGE_FACTORY);
        });
    }

    @Test
    void userPrimaryFactoryTakesThePrimaryFlagFromTheExportFactory() throws IOException {
        runner(CLICKHOUSE)
                .withUserConfiguration(UserPrimaryFactoryConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(primaryStorageFactoryDefinitions(context)).containsExactly("userStorageFactory");
                });
    }

    /**
     * The export factory returns the chosen per-backend bean itself, not a wrapper, so the class observed
     * through {@code getBean(StorageFactory.class)} is the same as before ADR-0003 in every combination.
     */
    @Test
    void exportFactoryReturnsTheChosenBackendBeanItself() throws IOException {
        runner(CLICKHOUSE, ELASTICSEARCH).run(context -> {
            assertThat(context.getBean(EXPORT_STORAGE_FACTORY))
                    .isSameAs(context.getBean("clickHouseStorageFactory"));
            assertThat(context.getBean(StorageFactory.class)).isInstanceOf(ClickHouseStorageFactoryBean.class);
        });
    }

    /**
     * The elected factory is reachable under two bean names, and Spring resolves the order of a streamed
     * bean by an identity lookup instance → bean name. Whichever name answers it, the elected factory
     * must come first: it is what export uses, and anything reading {@code orderedStream()} would
     * otherwise be told ClickHouse ranks below Elasticsearch.
     */
    @Test
    void electedFactoryComesFirstInTheOrderedStream() throws IOException {
        runner(CLICKHOUSE, ELASTICSEARCH).run(context ->
                assertThat(context.getBeanProvider(StorageFactory.class).orderedStream().findFirst())
                        .containsSame(context.getBean(EXPORT_STORAGE_FACTORY, StorageFactory.class)));
    }

    /**
     * The elected factory is registered under two bean names, so a destruction callback on it would be a
     * question of how many times it runs. {@code destroyMethod = ""} on the export factory suppresses
     * the inferred {@code close}/{@code shutdown}; {@code @PreDestroy} and {@link DisposableBean} are
     * another matter, so this pins that no factory has one and keeps the question theoretical. Three
     * contexts, because the fallbacks are exactly the factories that no backend configuration shows.
     */
    @Test
    void noStorageFactoryBeanCarriesADestructionCallback() throws IOException {
        assertNoDestructionCallbacks(allBackendsRunner());
        assertNoDestructionCallbacks(runner()); // noneStorageFactory
        assertNoDestructionCallbacks(runner().withBean(ActiveStorageProvider.class, StubStorageProvider::new));
    }

    /**
     * The export factory is a second bean name for an already-registered instance, so counting bean names
     * would report "multiple backends" for a single enabled backend.
     */
    @Test
    void singleBackendDoesNotWarnAboutMultipleBackends(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(output).doesNotContain(MULTIPLE_BACKENDS_WARNING);
        });
    }

    @Test
    void twoBackendsStillWarnAboutMultipleBackends(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE, ELASTICSEARCH).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(output).contains(MULTIPLE_BACKENDS_WARNING)
                    .contains("[ClickHouseStorageFactoryBean, ElasticSearchStorageFactoryBean]")
                    .contains("export will use ClickHouseStorageFactoryBean");
        });
    }

    /**
     * The warning names no mechanism, so these two lines are the whole account of how the export factory
     * was elected — docs/RUNBOOKS.md sends operators to them for the 2.8 → 2.9 change.
     */
    @Test
    void primaryHandOverToAnApplicationFactoryIsLogged(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE)
                .withUserConfiguration(UserPrimaryFactoryConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed());

        assertThat(output).contains("Application-declared @Primary StorageFactory [userStorageFactory] "
                + "takes over the export factory");
    }

    @Test
    void replacementByBeanNameIsLogged(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE)
                .withUserConfiguration(NamedFactoryConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed());

        assertThat(output).contains("Bean 'exportStorageFactory' is declared by the application; "
                + "marking it primary");
    }

    /**
     * A replacement by name is a separate instance rather than a second name for a backend bean, so an
     * identity-based count would announce a multi-backend setup to someone running a single backend.
     */
    @Test
    void replacingTheExportFactoryDoesNotCountAsASecondBackend(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE)
                .withUserConfiguration(NamedFactoryConfiguration.class)
                .run(context -> assertThat(context).hasNotFailed());

        assertThat(output).doesNotContain(MULTIPLE_BACKENDS_WARNING);
    }

    /**
     * ES+OS without ClickHouse: before 2.9 no bean carried {@code @Primary} here, so the context failed
     * with {@code NoUniqueBeanDefinitionException} while resolving the {@code exportersManager} argument.
     * The starter's own precedence must keep working with no application factory in sight.
     */
    @Test
    void esAndOsWithoutClickHouseStartsAndPicksElasticsearch() throws IOException {
        runner(ELASTICSEARCH, OPENSEARCH).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                    .isInstanceOf(ElasticSearchStorageFactoryBean.class);
        });
    }

    // --- #79: onec.log.exporter.preferred-storage ---

    @Test
    void preferredStorageSelectsRequestedBackendAheadOfOrder(CapturedOutput output) throws IOException {
        runner(CLICKHOUSE, ELASTICSEARCH)
                .withPropertyValues("onec.log.exporter.preferred-storage=elasticsearch")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isSameAs(context.getBean("elasticSearchStorageFactory"))
                            .isInstanceOf(ElasticSearchStorageFactoryBean.class);
                    assertThat(context.getBean(EXPORT_STORAGE_FACTORY))
                            .isSameAs(context.getBean("elasticSearchStorageFactory"));
                    assertThat(context.getBeanProvider(StorageFactory.class).orderedStream().findFirst())
                            .containsSame(context.getBean("elasticSearchStorageFactory", StorageFactory.class));
                });

        assertThat(output).contains("Export: using preferred storage backend: ELASTICSEARCH");
    }

    static Stream<Arguments> allSupportedPreferredStorages() {
        return Stream.of(
                Arguments.of(StorageType.CLICKHOUSE, ClickHouseStorageFactoryBean.class),
                Arguments.of(StorageType.ELASTICSEARCH, ElasticSearchStorageFactoryBean.class),
                Arguments.of(StorageType.OPENSEARCH, OpenSearchStorageFactoryBean.class),
                Arguments.of(StorageType.LOGSTASH, LogstashStorageFactoryBean.class),
                Arguments.of(StorageType.LOKI, LokiStorageFactoryBean.class),
                Arguments.of(StorageType.ALLOY, AlloyStorageFactoryBean.class),
                Arguments.of(StorageType.VICTORIALOGS, VictoriaLogsStorageFactoryBean.class),
                Arguments.of(StorageType.FILE, FileStorageFactoryBean.class));
    }

    @ParameterizedTest(name = "preferred-storage={0}")
    @MethodSource("allSupportedPreferredStorages")
    void preferredStorageSelectsEverySupportedBackend(StorageType storageType, Class<?> expectedFactoryClass)
            throws IOException {
        allBackendsRunner()
                .withPropertyValues("onec.log.exporter.preferred-storage=" + storageType.name())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isInstanceOf(expectedFactoryClass);
                });
    }

    @ParameterizedTest(name = "unavailable preferred-storage={0} falls back to @Order with WARN")
    @MethodSource("unavailablePreferredStorages")
    void unavailablePreferredStorageWarnsAndFallsBackToOrder(StorageType preferred, CapturedOutput output)
            throws IOException {
        runner(CLICKHOUSE)
                .withPropertyValues("onec.log.exporter.preferred-storage=" + preferred.name())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isInstanceOf(ClickHouseStorageFactoryBean.class);
                });

        assertThat(output).contains("Export: preferred storage " + preferred
                + " is not available, falling back to default @Order precedence");
    }

    static Stream<StorageType> unavailablePreferredStorages() {
        return Stream.of(StorageType.OPENSEARCH, StorageType.NONE, StorageType.PENDING);
    }

    @Test
    void invalidPreferredStorageFailsContextStartup() throws IOException {
        runner(CLICKHOUSE)
                .withPropertyValues("onec.log.exporter.preferred-storage=UNKNOWN_BACKEND")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void applicationPrimaryAndNamedOverridesStillOutrankPreferredStorage() throws IOException {
        runner(CLICKHOUSE, ELASTICSEARCH)
                .withPropertyValues("onec.log.exporter.preferred-storage=elasticsearch")
                .withUserConfiguration(UserPrimaryFactoryConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isInstanceOf(UserStorageFactory.class);
                });

        runner(CLICKHOUSE, ELASTICSEARCH)
                .withPropertyValues("onec.log.exporter.preferred-storage=elasticsearch")
                .withUserConfiguration(NamedFactoryConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(selectedFactoryOf(context.getBean(ExportersManager.class)))
                            .isInstanceOf(UserStorageFactory.class);
                });
    }

    private ApplicationContextRunner runner(String[]... backends) throws IOException {
        Files.writeString(tempDir.resolve("1CV8Clst.lst"), "{0,0,{0}}");

        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(OnecLogAutoConfiguration.class))
                .withPropertyValues(Stream.of(backends).flatMap(Stream::of).toArray(String[]::new))
                .withPropertyValues(
                        "onec.log.spill.enabled=false", // otherwise the manager holds the spill decorator
                        "onec.log.clst-folders[0].folder=" + tempDir);
    }

    // File is spelled out rather than kept as a constant beside the others: its directory is the
    // per-test @TempDir, which no static initialiser can see.
    private ApplicationContextRunner allBackendsRunner() throws IOException {
        return runner(CLICKHOUSE, ELASTICSEARCH, OPENSEARCH, LOGSTASH, LOKI, ALLOY, VICTORIALOGS)
                .withPropertyValues(
                        "onec.log.file.enabled=true",
                        "onec.log.file.output-directory=" + tempDir);
    }

    private static void assertNoDestructionCallbacks(ApplicationContextRunner runner) {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            for (String name : context.getBeanNamesForType(StorageFactory.class)) {
                assertThat(destructionCallbacksOf(context.getType(name)))
                        .as("storage factory bean '%s'", name)
                        .isEmpty();
            }
        });
    }

    // Walks the hierarchy: an inherited @PreDestroy runs just as surely as a declared one.
    private static List<String> destructionCallbacksOf(Class<?> type) {
        Stream<String> interfaces = Stream.of(AutoCloseable.class, DisposableBean.class)
                .filter(candidate -> candidate.isAssignableFrom(type))
                .map(Class::getSimpleName);
        Stream<String> annotated = Stream.<Class<?>>iterate(type, current -> current != null, Class::getSuperclass)
                .flatMap(current -> Stream.of(current.getDeclaredMethods()))
                .filter(method -> method.isAnnotationPresent(PreDestroy.class))
                .map(method -> "@PreDestroy " + method.getName());
        return Stream.concat(interfaces, annotated).toList();
    }

    private static Stream<Method> storageFactoryBeanMethods() {
        return Stream.of(ExportersManagerAutoConfiguration.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Bean.class))
                .filter(method -> StorageFactory.class.isAssignableFrom(method.getReturnType()));
    }

    /**
     * Every {@code StorageFactory} the auto-configuration declares for a backend — that is, all of them
     * bar the export factory and the two fallbacks that back off as soon as any factory exists.
     */
    private static List<String> perBackendFactoryBeanNames() {
        return storageFactoryBeanMethods()
                .filter(method -> !isFallback(method))
                .map(StorageFactoryExtensionPointTest::beanNameOf)
                .filter(name -> !EXPORT_STORAGE_FACTORY.equals(name))
                .toList();
    }

    /** A factory that backs off as soon as any other exists — {@code none} and {@code dynamic}. */
    private static boolean isFallback(Method beanMethod) {
        ConditionalOnMissingBean condition = beanMethod.getAnnotation(ConditionalOnMissingBean.class);
        return condition != null && Arrays.asList(condition.value()).contains(StorageFactory.class);
    }

    private static String beanNameOf(Method beanMethod) {
        String[] names = beanMethod.getAnnotation(Bean.class).name();
        return names.length > 0 ? names[0] : beanMethod.getName();
    }

    private static List<String> primaryStorageFactoryDefinitions(AssertableApplicationContext context) {
        var beanFactory = context.getSourceApplicationContext().getBeanFactory();
        return Stream.of(beanFactory.getBeanNamesForType(StorageFactory.class, true, false))
                .filter(name -> beanFactory.getBeanDefinition(name).isPrimary())
                .toList();
    }

    private static Object selectedFactoryOf(ExportersManager manager) {
        return ReflectionTestUtils.getField(manager, "storageFactory");
    }

    static final class UserStorageFactory implements StorageFactory {
        @Override
        public EventLogWriter createStorage(String dataBaseName) {
            throw new UnsupportedOperationException("not used in this test");
        }
    }

    static final class StubStorageProvider implements ActiveStorageProvider {
        @Override
        public Optional<DynamicStorageConfig> getActiveStorageConfig() {
            return Optional.empty();
        }
    }

    // Fully qualified: com.onec.log.manager.Configuration already owns the simple name in this package.
    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    static class UserPrimaryFactoryConfiguration {

        @Bean
        @Primary
        StorageFactory userStorageFactory() {
            return new UserStorageFactory();
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    static class UserOrderedFactoryConfiguration {

        @Bean
        @Order(-100)
        StorageFactory userStorageFactory() {
            return new UserStorageFactory();
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    static class NamedFactoryConfiguration {

        @Bean
        StorageFactory exportStorageFactory() {
            return new UserStorageFactory();
        }
    }
}
