package com.onec.log.server.controller;

import com.onec.log.manager.ExporterKey;
import com.onec.log.server.health.ExportersHealthIndicator;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.security.test.context.support.WithMockUser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Шов #86: число экспортёров в отказе одно на трёх поверхностях — плитка «В отказе»
 * ({@code failingExporters} в {@code /api/status}), гейдж {@code onec.log.manager.exporters.failing}
 * и деталь индикатора экспортёров в health.
 *
 * <p>Отказов <b>два</b>, по одному на каждый путь, которым плитка их набирает: конструктор
 * хранилища отказывает, и цикл крутится — ключ остаётся среди активных; конфигурация не
 * разрешается, и цикл выходит — от экспортёра остаётся одна запись об отказе. Поверхность,
 * потерявшая один из путей, разошлась бы с плиткой на единицу, и одного отказа для этого было бы
 * мало. Здорового экспортёра нет намеренно: записи об отказе у него нет ни при каком счёте, так что
 * ни одну поверхность он не проверяет. К тому же на первом шаге он сравнял бы число активных ключей
 * с числом отказов, и поверхность, по ошибке считающую активных, поймал бы только второй шаг; без
 * него её ловит уже первый.
 *
 * <p>Утверждаются <b>равенства</b>, а не абсолютные числа: гейдж и health равны плитке, плитка —
 * числу строк ERROR того же ответа. Контекст общий с #83–#85, и запись, которую соседний тест
 * оставил в окне после остановки, легла бы на все поверхности одинаково: абсолютное «2» от неё
 * краснело бы, равенства — нет. Что в счёт попали именно наши отказы, говорят статусы строк своих
 * экспортёров в том же ответе. Шаг после починки ловит и счёт по сериям: серия починенного
 * экспортёра переживает починку, и такое число обогнало бы строки ERROR — хоть в гейдже, хоть в
 * самой плитке.
 *
 * <p>Деталь health читается с бина индикатора, а не через {@code /actuator/health}: видимость
 * деталей по HTTP решает {@code show-details}, это настройка Spring, а не предмет шва, а своё
 * свойство у этого класса дало бы ему отдельный контекст вместо общего с #83–#85.
 */
class ExporterFailureCountIntegrationTest extends AbstractExporterFailureIntegrationTest {

    private static final String GAUGE = "onec.log.manager.exporters.failing";

    @TempDir
    Path tempDir;

    @Autowired
    MeterRegistry meterRegistry;

    @Autowired
    ExportersHealthIndicator exportersHealthIndicator;

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<String> createdInfoBases = new ArrayList<>();

    @AfterEach
    void tearDown() {
        createdInfoBases.forEach(exportersManager::stopExporterByKey);
    }

    @Test
    @WithMockUser(roles = "USER")
    void failingCount_isTheSameOnTheTileTheGaugeAndHealth_andFollowsRecovery() throws Exception {
        MODE_BY_DATABASE.put("F86-LOOP", StorageMode.BROKEN_STORAGE);
        MODE_BY_DATABASE.put("F86-EXIT", StorageMode.UNRESOLVED_CONFIG);

        String loopPath = createInfoBase("uuid-loop");
        String exitPath = createInfoBase("uuid-exit");
        exportersManager.addDirectExporter(loopPath, "F86-LOOP", "S1");
        exportersManager.addDirectExporter(exitPath, "F86-EXIT", "S1");

        String loopKey = new ExporterKey(loopPath, "S1").toKey();
        awaitLoopExit(new ExporterKey(exitPath, "S1").toKey());
        awaitOnTestThread("отказ " + loopKey + " записан, а цикл не вышел")
                .until(() -> exportersManager.getActiveExporters().contains(loopKey)
                        && exportersManager.getExporterFailures().containsKey(loopKey));

        awaitSurfacesAgree(Map.of("F86-LOOP", "ERROR", "F86-EXIT", "ERROR"));

        Health health = exportersHealthIndicator.health();
        assertThat(health.getStatus())
                .as("индикатор экспортёров остаётся UP при любом числе отказов")
                .isEqualTo(Status.UP);
        assertThat(health.getDetails().toString())
                .as("в деталь health уходит только число — ни причин, ни ключей, ни путей")
                .doesNotContain("API_KEY", CONFIG_REASON, SECRET, loopPath, exitPath, "uuid-");

        MODE_BY_DATABASE.put("F86-LOOP", StorageMode.HEALTHY);

        awaitSurfacesAgree(Map.of("F86-LOOP", "RUNNING", "F86-EXIT", "ERROR"));
    }

    private String createInfoBase(String directory) throws IOException {
        String path = createInfoBaseDirectory(tempDir.resolve(directory));
        createdInfoBases.add(path);
        return path;
    }

    /**
     * Ждёт, пока строки своих экспортёров не придут в {@code expectedStatuses}, плитка — не совпадёт
     * с числом строк ERROR, а гейдж и health — не покажут то же число, что плитка в том же ответе. Ожидание, а не один замер: гейдж и health
     * читают менеджер вживую, а снимок {@code /api/status} кешируется на секунду. Не дождавшись,
     * падает с последними значениями — видно, какая поверхность разошлась.
     */
    private void awaitSurfacesAgree(Map<String, String> expectedStatuses) {
        awaitOnTestThread("строки " + expectedStatuses + " и одно число на трёх поверхностях")
                .untilAsserted(() -> {
                    JsonNode status = json.readTree(mockMvc.perform(get("/api/status"))
                            .andReturn().getResponse().getContentAsString());
                    assertThat(statusesOf(status, expectedStatuses.keySet()))
                            .as("статусы своих экспортёров в /api/status")
                            .isEqualTo(expectedStatuses);
                    int tile = status.path("failingExporters").asInt(-1);
                    // Плитка — эталон для двух других, поэтому сама сверяется со строками: иначе
                    // счёт по сериям, пролезший и в неё, сошёлся бы с гейджем и health, и шаг после
                    // починки прошёл бы с числом 2 при одной строке ERROR.
                    assertThat(tile)
                            .as("плитка обязана считать строки ERROR того же ответа")
                            .isEqualTo(errorRowsOf(status));
                    assertThat(Map.of("gauge", gaugeCount(), "health", healthCount()))
                            .as("гейдж и health обязаны показывать то же число, что плитка (%d)", tile)
                            .containsExactlyInAnyOrderEntriesOf(Map.of("gauge", tile, "health", tile));
                });
    }

    private static int errorRowsOf(JsonNode status) {
        int errors = 0;
        for (JsonNode row : status.path("exporters")) {
            if ("ERROR".equals(row.path("status").asString())) {
                errors++;
            }
        }
        return errors;
    }

    private static Map<String, String> statusesOf(JsonNode status, Set<String> names) {
        Map<String, String> statuses = new HashMap<>();
        for (JsonNode row : status.path("exporters")) {
            String name = row.path("name").asString();
            if (names.contains(name)) {
                statuses.put(name, row.path("status").asString());
            }
        }
        return statuses;
    }

    private int gaugeCount() {
        Gauge gauge = meterRegistry.find(GAUGE).gauge();
        return gauge == null ? -1 : (int) gauge.value();
    }

    private int healthCount() {
        return exportersHealthIndicator.health().getDetails().get("failingExporters")
                instanceof Integer failing ? failing : -1;
    }
}
