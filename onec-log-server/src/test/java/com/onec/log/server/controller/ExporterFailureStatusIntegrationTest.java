package com.onec.log.server.controller;

import com.onec.log.manager.ExporterKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.test.context.support.WithMockUser;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Главный шов #83 и #84: что видит потребитель {@code /api/status}, когда экспортёр не пишет.
 *
 * <p>Два механизма за одним симптомом, и шов один на оба. Конструктор хранилища отказывает — цикл
 * экспортёра не выходит, он ждёт паузу повторной попытки и повторяет сессию (#83). Конфигурация
 * не разрешается (хранилище удалено) — цикл выходит, и в менеджере от экспортёра остаётся одна
 * запись об отказе (#84).
 *
 * <p>Доказательство дефекта: на коде до правки сюда приходит {@code RUNNING} с пустой причиной —
 * зелёное «Активен» при нулевом потоке событий. Проверяется вся цепочка сразу: запись об отказе в
 * менеджере, read-метод, статус и текст причины в ответе, маскирование пароля и снятие причины,
 * когда экспортёр заработал.
 *
 * <p>Фикстура — подставленная фабрика, режимы отказа, каталог инфобазы — общая со швом #85 и
 * описана в {@link AbstractExporterFailureIntegrationTest}.
 */
class ExporterFailureStatusIntegrationTest extends AbstractExporterFailureIntegrationTest {

    @TempDir
    Path tempDir;

    private String infoBasePath;
    private final List<String> createdInfoBases = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        infoBasePath = createInfoBase("uuid1");
    }

    @AfterEach
    void tearDown() {
        // Голый путь гасит все экспортёры пути — и снимает запись об отказе, как это делает
        // остановка оператором.
        createdInfoBases.forEach(exportersManager::stopExporterByKey);
    }

    private String createInfoBase(String directory) throws IOException {
        String path = createInfoBaseDirectory(tempDir.resolve(directory));
        createdInfoBases.add(path);
        return path;
    }

    @Test
    @WithMockUser(roles = "USER")
    void exporterWithFailingStorage_isReportedAsErrorWithAMaskedReason() throws Exception {
        exportersManager.addDirectExporter(infoBasePath, "DB1", "S1");

        // Условие про собственный экспортёр, а не про любой ERROR в ответе: контекст Spring общий на
        // класс, а снимок статуса кешируется на секунду, поэтому «любой ERROR» ловит и строки
        // соседнего теста, ещё не вытесненные из кеша.
        String body = awaitBody(json -> json.contains("\"name\":\"DB1\"")
                && json.contains("\"status\":\"ERROR\""));

        assertThat(body)
                .as("отказавший экспортёр обязан приезжать со статусом ERROR, а не RUNNING")
                .contains("\"status\":\"ERROR\"");
        assertThat(body)
                .as("поле причины обязано быть заполнено")
                .contains("API_KEY authentication requires apiKey");
        assertThat(body)
                .as("/api/status открыт роли USER — пароль из строки подключения в тело попасть не может")
                .doesNotContain(SECRET);
        // Единственный случай, где ключ приходит из двух источников сразу: цикл не вышел, поэтому
        // ключ есть и среди активных, и среди отказавших. Отказы с вышедшим циклом из соседнего
        // теста этот класс дефекта не проверяют — их в активных нет вовсе.
        assertThat(countOf(body, "\"key\":\"" + new ExporterKey(infoBasePath, "S1").toKey() + "\""))
                .as("ключ, одновременно активный и в отказе, даёт одну строку, а не две")
                .isEqualTo(1);
        assertThat(body)
                .as("в /api/status (роль USER) должны отдаваться failureSince (ISO-8601 UTC) и consecutiveFailures (#98)")
                .containsPattern("\"failureSince\":\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")
                .containsPattern("\"consecutiveFailures\":[1-9]\\d*");
    }

    @Test
    @WithMockUser(roles = "USER")
    void reasonDisappears_onceTheExporterWorksAgain() throws Exception {
        exportersManager.addDirectExporter(infoBasePath, "DB1", "S1");
        awaitBody(json -> json.contains("\"status\":\"ERROR\""));

        DEFAULT_MODE.set(StorageMode.HEALTHY);

        // Условие требует и присутствия экспортёра: «нет ERROR» само по себе выполняется на пустом
        // списке, то есть прошло бы и при экспортёре, пропавшем с экрана вовсе.
        String body = awaitBody(json -> json.contains("\"status\":\"RUNNING\"")
                && !json.contains("\"status\":\"ERROR\""));
        assertThat(body)
                .as("экспортёр обязан остаться на экране и вернуться в рабочий статус")
                .contains("\"status\":\"RUNNING\"");
        assertThat(body)
                .as("причина обязана исчезнуть, как только экспортёр заработал")
                .doesNotContain("API_KEY authentication requires apiKey")
                .contains("\"failureSince\":null")
                .contains("\"consecutiveFailures\":null");
    }

    /**
     * Шов #84: экспортёр, чья конфигурация не разрешилась, остаётся на экране, хотя его цикл вышел
     * и в менеджере от него не осталось ни имени, ни storageId, ни серий метрик.
     *
     * <p>Доказательство дефекта: до правки такой экспортёр не приезжает в {@code /api/status}
     * вовсе — его нет ни среди активных ключей, ни среди имён из метрик, потому что он ни разу
     * ничего не записал.
     *
     * <p>Экспортёров <b>три</b>, и порядок их отказа расходится с алфавитным в обе стороны:
     * первым отказывает {@code DB-B}, последним {@code DB-C}, а по имени первым идёт {@code DB-A}.
     * Двух экспортёров для этого мало: при любом их порядке правильный по имени оказывается либо
     * самым давним отказом, либо самым свежим, и одна из двух реализаций «по свежести» остаётся
     * зелёной. С тремя виновник по имени не совпадает ни с одним из краёв по времени, поэтому
     * одного ответа хватает, чтобы отличить выбор по имени от выбора по свежести в любую сторону.
     *
     * <p>Временно́е утверждение («сводка не изменилась между двумя запросами») здесь бессильно:
     * снимок статуса кешируется на секунду, и второй запрос вернул бы тот же объект при любой
     * реализации выбора.
     */
    @Test
    @WithMockUser(roles = "USER")
    void exporterWhoseLoopExited_staysOnScreenWithADeterministicBanner() throws Exception {
        DEFAULT_MODE.set(StorageMode.UNRESOLVED_CONFIG);

        // Ожидание выхода цикла после каждого — оно же фиксирует порядок отказов: у ключа с
        // вышедшим циклом lastAttempt замирает до тика ревайвала, то есть на всё окно теста.
        String pathB = createInfoBase("uuid-b");
        exportersManager.addDirectExporter(pathB, "DB-B", "S1");
        awaitLoopExit(new ExporterKey(pathB, "S1").toKey());

        String pathA = createInfoBase("uuid-a");
        exportersManager.addDirectExporter(pathA, "DB-A", "S1");
        awaitLoopExit(new ExporterKey(pathA, "S1").toKey());

        String pathC = createInfoBase("uuid-c");
        exportersManager.addDirectExporter(pathC, "DB-C", "S1");
        awaitLoopExit(new ExporterKey(pathC, "S1").toKey());

        String body = awaitBody(json -> json.contains("\"name\":\"DB-A\"")
                && json.contains("\"name\":\"DB-B\"")
                && json.contains("\"name\":\"DB-C\""));

        assertThat(body)
                .as("экспортёр с вышедшим циклом обязан остаться в списке")
                .contains("\"name\":\"DB-A\"", "\"name\":\"DB-B\"", "\"name\":\"DB-C\"");
        assertThat(countOf(body, "\"name\":\"DB-A\""))
                .as("ключ не задваивается между источниками")
                .isEqualTo(1);
        assertThat(body)
                .as("имя берётся из записи об отказе, а не из basename пути инфобазы")
                .doesNotContain("\"name\":\"uuid-a\"", "\"name\":\"uuid-b\"", "\"name\":\"uuid-c\"");
        assertThat(body)
                .as("причина обязана доехать до строки")
                .contains(CONFIG_REASON);
        assertThat(body)
                .as("виновник сводки выбирается по имени: DB-A, хотя первым отказал DB-B, "
                        + "а последним — DB-C")
                .contains("\"lastError\":\"DB-A: ");
        // Точное число не утверждается: контекст Spring общий на класс, и соседний тест может
        // держать свой отказ. Утверждается инвариант поля — оно считает ровно строки в отказе, —
        // и то, что оба наших экспортёра в него попали.
        assertThat(failingExportersOf(body))
                .as("failingExporters обязано совпадать с числом строк в отказе")
                .isEqualTo(countOf(body, "\"status\":\"ERROR\""))
                .as("все три отказавших экспортёра обязаны попасть в счёт")
                .isGreaterThanOrEqualTo(3);
    }

    /** Значение {@code failingExporters} из тела ответа. */
    private static int failingExportersOf(String body) {
        Matcher matcher = Pattern.compile("\"failingExporters\":(\\d+)").matcher(body);
        assertThat(matcher.find()).as("поле failingExporters обязано быть в ответе").isTrue();
        return Integer.parseInt(matcher.group(1));
    }

    private static int countOf(String haystack, String needle) {
        int count = 0;
        for (int idx = haystack.indexOf(needle); idx >= 0; idx = haystack.indexOf(needle, idx + 1)) {
            count++;
        }
        return count;
    }

    /**
     * Опрашивает {@code /api/status} до выполнения условия. Ожидание, а не единственный запрос:
     * экспортёр поднимается на своём потоке, а снимок статуса кешируется на секунду. Не дождавшись,
     * падает с последним телом ответа в сообщении — видно, что пришло вместо ожидаемого.
     */
    private String awaitBody(java.util.function.Predicate<String> condition) {
        AtomicReference<String> body = new AtomicReference<>("");
        awaitOnTestThread("тело /api/status").untilAsserted(() -> {
            body.set(mockMvc.perform(get("/api/status")).andReturn().getResponse().getContentAsString());
            assertThat(condition.test(body.get()))
                    .as("условие ожидания не выполнилось; последнее тело /api/status: %s", body.get())
                    .isTrue();
        });
        return body.get();
    }

}
