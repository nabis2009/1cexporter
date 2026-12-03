package com.onec.log.server.controller;

import com.onec.log.core.exception.ConfigurationException;
import com.onec.log.manager.ExportersManager;
import com.onec.log.manager.StorageFactory;
import com.onec.log.testkit.NoOpEventLogWriter;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

/**
 * Общая фикстура швов отказа экспортёра (#83–#85): настоящий {@link ExportersManager} и
 * подставленная фабрика хранилища, которая отказывает так, как велит тест.
 *
 * <p>Фабрика подменяется {@code @Primary}-бином — тот самый способ, который
 * {@code docs/EXTENSION_POINTS.md} обещает приложению (ADR-0003).
 *
 * <p><b>Один базовый класс — один контекст Spring на все швы.</b> Конфигурация фабрики и
 * {@link DynamicPropertySource} объявлены здесь, поэтому у наследников одинаковый ключ кеша
 * контекста. Цена — общее состояние: снимок статуса кешируется на секунду, так что условия ожидания
 * в тестах обязаны называть свой экспортёр, а не «любой в отказе».
 *
 * <p>Настоящих {@code .lgp} не нужно: хранилище создаётся до чтения журнала, поэтому достаточно
 * каталога с пустым {@code 1Cv8.lgf} — без него менеджер вообще не поднимет экспортёр.
 */
@SpringBootTest
@Import(AbstractExporterFailureIntegrationTest.FailingStorageConfig.class)
abstract class AbstractExporterFailureIntegrationTest {

    /** Пароль в сообщении отказа: ровно то, что {@code CredentialMasker} обязан убрать из ответа. */
    static final String SECRET = "sup3rs3cr3t";

    static final String BROKEN_REASON =
            "API_KEY authentication requires apiKey; url=http://user:" + SECRET + "@loki:3100/push";

    /** Сообщение отказа разрешения конфигурации — ровно то, что бросает DynamicStorageFactory. */
    static final String CONFIG_REASON = "Storage not found: S1";

    /** Что подставленная фабрика делает, создавая хранилище базы. */
    enum StorageMode {
        /** Конструктор хранилища отказывает: цикл экспортёра не выходит. */
        BROKEN_STORAGE,
        /** Конфигурация не разрешается: цикл выходит, ключ освобождается. */
        UNRESOLVED_CONFIG,
        /** Хранилище создаётся: экспортёр работает. */
        HEALTHY
    }

    /** Режим баз, которым тест не задал свой. Общий на класс: контекст создаётся раньше теста. */
    static final AtomicReference<StorageMode> DEFAULT_MODE = new AtomicReference<>(StorageMode.BROKEN_STORAGE);

    /** Режим по имени базы — сильнее режима по умолчанию: так в одной папке одна база отказывает. */
    static final Map<String, StorageMode> MODE_BY_DATABASE = new ConcurrentHashMap<>();

    /** Каталог реестра и хранилищ на весь контекст: тесты заводят регистрации штатно, и те пишутся. */
    static Path registryDirectory;

    @TestConfiguration
    static class FailingStorageConfig {
        @Bean
        @Primary
        StorageFactory failingStorageFactory() {
            return dataBaseName -> switch (MODE_BY_DATABASE.getOrDefault(dataBaseName, DEFAULT_MODE.get())) {
                case BROKEN_STORAGE -> throw new IllegalArgumentException(BROKEN_REASON);
                case UNRESOLVED_CONFIG -> throw new ConfigurationException(CONFIG_REASON);
                case HEALTHY -> new NoOpEventLogWriter();
            };
        }
    }

    /**
     * Свои {@code exporters.json} и {@code storages.json} — потому что тесты в них пишут, а общий
     * {@code exporters.json} модуля не место для тестовых регистраций. Реальный путь: PathValidator
     * отвергает пути через символические ссылки, а временный каталог macOS лежит под {@code /var} —
     * ссылкой на {@code /private/var}.
     */
    @DynamicPropertySource
    static void isolatedRegistryFiles(DynamicPropertyRegistry registry) throws IOException {
        registryDirectory = Files.createTempDirectory("exporter-failure-it").toRealPath();
        registryDirectory.toFile().deleteOnExit();
        registry.add("onec.log.server.exporters-file", () -> registryDirectory.resolve("exporters.json").toString());
        registry.add("onec.log.server.storages-file", () -> registryDirectory.resolve("storages.json").toString());
    }

    @Autowired
    WebApplicationContext context;

    @Autowired
    ExportersManager exportersManager;

    MockMvc mockMvc;

    @BeforeEach
    void setUpFixture() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @AfterEach
    void resetStorageModes() {
        MODE_BY_DATABASE.clear();
        DEFAULT_MODE.set(StorageMode.BROKEN_STORAGE);
    }

    /**
     * Каталог информационной базы с пустым {@code 1Cv8.lgf}.
     *
     * @return путь инфобазы, как его отдают менеджеру
     */
    static String createInfoBaseDirectory(Path infoBase) throws IOException {
        Files.createDirectories(infoBase.resolve("1Cv8Log"));
        Files.createFile(infoBase.resolve("1Cv8Log").resolve("1Cv8.lgf"));
        return infoBase.toString();
    }

    /**
     * Ждёт состояния «цикл вышел, запись об отказе жива» — того, в котором от экспортёра в менеджере
     * осталась одна запись об отказе.
     */
    void awaitLoopExit(String compositeKey) {
        awaitOnTestThread("экспортёр " + compositeKey + " дошёл до состояния «цикл вышел, отказ записан»")
                .until(() -> !exportersManager.getActiveExporters().contains(compositeKey)
                        && exportersManager.getExporterFailures().containsKey(compositeKey));
    }

    /**
     * Ожидание, которое опрашивает в потоке теста. По умолчанию Awaitility опрашивает в своём потоке,
     * а {@code @WithMockUser} кладёт пользователя в контекст безопасности потока теста — запросы
     * MockMvc из чужого потока ушли бы анонимными и получили бы отказ вместо ответа.
     */
    static ConditionFactory awaitOnTestThread(String alias) {
        return await(alias).atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).pollInSameThread();
    }
}
