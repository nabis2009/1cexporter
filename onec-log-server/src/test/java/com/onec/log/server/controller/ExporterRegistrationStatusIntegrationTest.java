package com.onec.log.server.controller;

import com.onec.log.manager.ExporterKey;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.StorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Главный шов #85: что видит администратор на {@code /api/exporters}, когда экспортёр регистрации
 * не пишет.
 *
 * <p>Доказательство дефекта: на коде до правки сюда приходит {@code RUNNING} — у экспортёра, который
 * крутится в цикле и отказывает, ключ среди активных, а у экспортёра, чей цикл вышел, срабатывает
 * сохранённый в {@code exporters.json} статус, записанный при добавлении. Причины в ответе нет вовсе.
 *
 * <p>Регистрации заводятся штатно — {@code POST /api/exporters/direct} и {@code /folders}, — потому
 * что статус регистрации сводит её экспортёры по правилу принадлежности, и подсовывать менеджеру
 * ключи в обход реестра значило бы проверять не тот путь. Режим отказа задаётся по имени базы: так в
 * одной папке одна база отказывает, а соседняя пишет. Фикстура общая со швом #83–#84 —
 * {@link AbstractExporterFailureIntegrationTest}.
 */
class ExporterRegistrationStatusIntegrationTest extends AbstractExporterFailureIntegrationTest {

    private static final String STORAGE_ID = "s-85";

    private final JsonMapper json = JsonMapper.builder().build();

    @Autowired
    private ExporterRegistryService registryService;

    @Autowired
    private StorageService storageService;

    private Path workDirectory;
    private final List<String> createdPaths = new ArrayList<>();
    private final List<String> createdRegistrations = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        workDirectory = Files.createTempDirectory(registryDirectory, "work");
        if (storageService.findById(STORAGE_ID).isEmpty()) {
            storageService.save(StorageDto.builder()
                    .id(STORAGE_ID)
                    .type("clickhouse")
                    .name("CH-85")
                    .url("jdbc:clickhouse://localhost:8123")
                    .build());
        }
    }

    @AfterEach
    void tearDown() {
        // Как оператор: снять регистрацию и погасить её экспортёры. Остановка по голому пути заодно
        // снимает запись об отказе — иначе строка этого теста висела бы в общем снимке.
        createdRegistrations.forEach(id -> {
            exportersManager.removeClstFolder(id);
            registryService.delete(id);
        });
        createdPaths.forEach(exportersManager::stopExporterByKey);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void directRegistration_whoseExporterFailsInItsLoop_isErrorWithAMaskedReason_onBothScreens() throws Exception {
        MODE_BY_DATABASE.put("R85-LOOP", StorageMode.BROKEN_STORAGE);
        String path = createInfoBase("uuid-loop");
        String id = addDirect(path, "R85-LOOP");
        String key = new ExporterKey(path, STORAGE_ID).toKey();

        JsonNode registration = awaitRegistration(id, reg -> assertThat(reg.path("status").asString())
                .as("экспортёр, который крутится в цикле и отказывает, не «Активен»")
                .isEqualTo("ERROR"));

        JsonNode failure = onlyFailure(registration);
        assertThat(failure.path("key").asString()).isEqualTo(key);
        assertThat(failure.path("databaseName").asString()).isEqualTo("R85-LOOP");
        assertThat(failure.path("reason").asString()).contains("API_KEY authentication requires apiKey");
        assertThat(java.time.Instant.parse(failure.path("since").asString()))
                .as("failures[].since обязан быть валидным ISO-8601 Instant (#98)")
                .isNotNull();
        assertThat(failure.path("consecutiveFailures").asInt())
                .as("failures[].consecutiveFailures обязан быть >= 1 (#98)")
                .isGreaterThanOrEqualTo(1);
        assertThat(registration.toString())
                .as("причина маскируется и на странице, закрытой ролью ADMIN")
                .doesNotContain(SECRET);

        JsonNode single = json.readTree(body(get("/api/exporters/" + id)));
        assertThat(single.path("status").asString())
                .as("GET /{id} отдаёт то же представление, что и список, а не сохранённый статус")
                .isEqualTo("ERROR");
        assertThat(single.path("failures")).hasSize(1);

        JsonNode statusRow = statusRowOf(key);
        assertThat(statusRow.path("status").asString())
                .as("один ключ — один статус на обоих экранах")
                .isEqualTo("ERROR");
        assertThat(statusRow.path("lastError").asString()).isEqualTo(failure.path("reason").asString());
        assertThat(statusRow.path("failureSince").asString())
                .as("начало отказа совпадает между /api/status и /api/exporters (#98)")
                .isEqualTo(failure.path("since").asString());
        assertThat(statusRow.path("consecutiveFailures").asInt())
                .as("число попыток совпадает между /api/status и /api/exporters (#98)")
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void directRegistration_whoseLoopExited_isErrorAndNotTheStoredRunning() throws Exception {
        MODE_BY_DATABASE.put("R85-EXIT", StorageMode.UNRESOLVED_CONFIG);
        String path = createInfoBase("uuid-exit");
        String id = addDirect(path, "R85-EXIT");
        awaitLoopExit(new ExporterKey(path, STORAGE_ID).toKey());

        assertThat(registryService.findById(id).orElseThrow().getStatus())
                .as("предусловие: в реестре лежит RUNNING, записанный при добавлении")
                .isEqualTo("RUNNING");

        JsonNode registration = awaitRegistration(id, reg -> assertThat(reg.path("status").asString())
                .as("ключей среди активных нет, но отказ важнее сохранённого RUNNING")
                .isEqualTo("ERROR"));

        JsonNode failure = onlyFailure(registration);
        assertThat(failure.path("databaseName").asString())
                .as("имя из записи об отказе, а не basename пути")
                .isEqualTo("R85-EXIT");
        assertThat(failure.path("reason").asString()).contains(CONFIG_REASON);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void folderRegistration_withOneFailingBase_isErrorAndNamesOnlyThatBase() throws Exception {
        MODE_BY_DATABASE.put("R85-F-OK", StorageMode.HEALTHY);
        MODE_BY_DATABASE.put("R85-F-BAD", StorageMode.BROKEN_STORAGE);
        Path cluster = Files.createDirectories(workDirectory.resolve("cluster"));
        Files.writeString(cluster.resolve("1CV8Clst.lst"),
                "{0,0,{2,{\"uuid-ok\",0,0,0,0,\"R85-F-OK\"},{\"uuid-bad\",0,0,0,0,\"R85-F-BAD\"}}}");
        String healthyKey = new ExporterKey(createInfoBase(cluster.resolve("uuid-ok")), STORAGE_ID).toKey();
        createInfoBase(cluster.resolve("uuid-bad"));
        String id = addFolder(cluster.toString());

        awaitOnTestThread("здоровая база папки пишет")
                .untilAsserted(() -> assertThat(statusRowOf(healthyKey).path("status").asString())
                        .isEqualTo("RUNNING"));
        JsonNode registration = awaitRegistration(id, reg -> assertThat(reg.path("status").asString())
                .as("отказ одной базы красит всю регистрацию, хотя соседняя пишет")
                .isEqualTo("ERROR"));

        assertThat(onlyFailure(registration).path("databaseName").asString())
                .as("в отказах названа ровно отказавшая база")
                .isEqualTo("R85-F-BAD");
    }

    /**
     * Круг «отдали → вернули → сохранили» (ADR-0004 п. 2): клиент API, отправивший полученное
     * обратно, не приносит в {@code exporters.json} ни причины, ни выведенного статуса.
     *
     * <p>Статус проверяется на выключенной регистрации: у включённой запуск в том же PUT
     * перезаписал бы его своим, и принятый из тела статус был бы не виден.
     */
    @Test
    @WithMockUser(roles = "ADMIN")
    void putOfWhatGetReturned_bringsNeitherTheFailureNorTheStatusIntoTheFile() throws Exception {
        MODE_BY_DATABASE.put("R85-RT", StorageMode.BROKEN_STORAGE);
        String path = createInfoBase("uuid-rt");
        String id = addDirect(path, "R85-RT");
        ObjectNode registration = (ObjectNode) awaitRegistration(id,
                reg -> assertThat(reg.path("status").asString()).isEqualTo("ERROR"));

        JsonNode saved = json.readTree(body(put("/api/exporters/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(registration.toString())));

        assertThat(saved.has("failures"))
                .as("ответ PUT — то же представление, что и список")
                .isTrue();
        String file = Files.readString(registryDirectory.resolve("exporters.json"));
        assertThat(file)
                .as("причина не персистится (ADR-0004 п. 1)")
                .doesNotContain("failures")
                .doesNotContain("API_KEY authentication requires apiKey");

        registration.put("status", "FROM-THE-BODY");
        registration.put("enabled", false);
        body(put("/api/exporters/" + id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(registration.toString()));

        assertThat(Files.readString(registryDirectory.resolve("exporters.json")))
                .as("статус выводит сервер; PUT его из тела не берёт")
                .doesNotContain("FROM-THE-BODY");
    }

    /**
     * #106: сохранение хранилища снимает паузу повторной попытки и сразу поднимает экспортёр, чей
     * цикл вышел, не дожидаясь ни конца паузы, ни минутного тика ревайвала.
     */
    @Test
    @WithMockUser(roles = "ADMIN")
    void savingStorage_liftsRetryPauseAndRevivesExitedExporterImmediately() throws Exception {
        MODE_BY_DATABASE.put("R106-SAVE", StorageMode.UNRESOLVED_CONFIG);
        String path = createInfoBase("uuid-106");
        String id = addDirect(path, "R106-SAVE");
        String key = new ExporterKey(path, STORAGE_ID).toKey();
        awaitLoopExit(key);

        MODE_BY_DATABASE.put("R106-SAVE", StorageMode.HEALTHY);
        body(post("/api/storages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "id", STORAGE_ID,
                        "type", "clickhouse",
                        "name", "CH-85",
                        "url", "jdbc:clickhouse://localhost:8123"))));

        awaitRegistration(id, reg -> assertThat(reg.path("status").asString())
                .as("после сохранения хранилища экспортёр обязан подняться сразу, не дожидаясь ревайвала (#106)")
                .isEqualTo("RUNNING"));
    }

    /**
     * #108: POST /api/exporters/direct на экспортёр, ждущий паузу повторной попытки, возвращает
     * {@code reason: "RETRY_PAUSED"} вместо неточного «already running or log not found».
     */
    @Test
    @WithMockUser(roles = "ADMIN")
    void addDirect_whenKeyIsInRetryPause_returnsRetryPausedReason() throws Exception {
        MODE_BY_DATABASE.put("R108-PAUSE", StorageMode.UNRESOLVED_CONFIG);
        String path = createInfoBase("uuid-108");
        addDirect(path, "R108-PAUSE");
        awaitLoopExit(new ExporterKey(path, STORAGE_ID).toKey());

        JsonNode secondResponse = json.readTree(body(post("/api/exporters/direct")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "path", path, "name", "R108-PAUSE", "storageIds", List.of(STORAGE_ID))))));
        createdRegistrations.add(secondResponse.path("registrationId").asString());

        assertThat(secondResponse.path("started").asBoolean()).isFalse();
        assertThat(secondResponse.path("reason").asString()).isEqualTo("RETRY_PAUSED");
        assertThat(secondResponse.path("message").asString()).contains("retry pause");
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private String createInfoBase(String directory) throws IOException {
        return createInfoBase(workDirectory.resolve(directory));
    }

    /** Каталог инфобазы — с учётом его в уборке после теста. */
    private String createInfoBase(Path infoBase) throws IOException {
        String path = createInfoBaseDirectory(infoBase);
        createdPaths.add(path);
        return path;
    }

    private String addDirect(String path, String name) throws Exception {
        return registrationIdOf(body(post("/api/exporters/direct")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "path", path, "name", name, "storageIds", List.of(STORAGE_ID))))));
    }

    private String addFolder(String folder) throws Exception {
        return registrationIdOf(body(post("/api/exporters/folders")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of(
                        "folder", folder, "storageIds", List.of(STORAGE_ID))))));
    }

    private String registrationIdOf(String response) {
        String id = json.readTree(response).path("registrationId").asString();
        assertThat(id).as("регистрация обязана сохраниться: " + response).isNotBlank();
        createdRegistrations.add(id);
        return id;
    }

    private static JsonNode onlyFailure(JsonNode registration) {
        JsonNode failures = registration.path("failures");
        assertThat(failures).as("отказы экспортёров регистрации: " + registration).hasSize(1);
        return failures.get(0);
    }

    /** Строка экспортёра в {@code /api/status}, или пустой узел, если строки нет. */
    private JsonNode statusRowOf(String key) throws Exception {
        for (JsonNode row : json.readTree(body(get("/api/status"))).path("exporters")) {
            if (key.equals(row.path("key").asString())) {
                return row;
            }
        }
        return json.createObjectNode();
    }

    /** Регистрация в {@code /api/exporters}, или пустой узел, если её нет. */
    private JsonNode registrationOf(String id) throws Exception {
        for (JsonNode candidate : json.readTree(body(get("/api/exporters")))) {
            if (id.equals(candidate.path("id").asString())) {
                return candidate;
            }
        }
        return json.createObjectNode();
    }

    /**
     * Опрашивает {@code /api/exporters}, пока регистрация не удовлетворит требованию. Ожидание, а не
     * единственный запрос: экспортёр поднимается на своём потоке, а снимок статуса кешируется на
     * секунду. Требование всегда про свою регистрацию — контекст общий, и «любой ERROR» поймал бы
     * соседа. Не дождавшись, падает с последним несработавшим утверждением: видно, что пришло
     * вместо ожидаемого.
     */
    private JsonNode awaitRegistration(String id, Consumer<JsonNode> requirement) {
        AtomicReference<JsonNode> last = new AtomicReference<>();
        awaitOnTestThread("регистрация " + id)
                .untilAsserted(() -> {
                    JsonNode registration = registrationOf(id);
                    last.set(registration);
                    requirement.accept(registration);
                });
        return last.get();
    }

    private String body(RequestBuilder request) throws Exception {
        return mockMvc.perform(request).andReturn().getResponse().getContentAsString();
    }
}
