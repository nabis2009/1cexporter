package com.onec.log.server.controller;

import com.onec.log.server.dto.ExporterRegistrationDto;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Контрактные проверки статических скриптов интерфейса:
 * <ul>
 *   <li>#80 — все серверные статусы регистраций и экспортёров (включая {@code NO_STORAGE}) имеют
 *       запись в картах бейджей {@code exporters.js} и {@code dashboard.js};</li>
 *   <li>#101 — фоновые запросы {@code dashboard.js} к {@code /api/status} передают
 *       {@code X-Requested-With: XMLHttpRequest}, чтобы браузер не открывал окно входа Basic.</li>
 * </ul>
 */
class StaticUiContractTest {

    private static final Pattern STATUS_BADGE_BLOCK =
            Pattern.compile("(?:var|const)\\s+statusBadge\\s*=\\s*\\{(.*?)};", Pattern.DOTALL);

    @Test
    void exportersJs_mapsEveryRegistrationStatusIncludingNoStorage() throws IOException {
        String js = readStaticJs("exporters.js");
        String badgeBlock = extractStatusBadgeBlock(js, "exporters.js");

        List<String> serverStatuses = List.of(
                ExporterRegistrationDto.STATUS_REGISTERED,
                ExporterRegistrationDto.STATUS_RUNNING,
                ExporterRegistrationDto.STATUS_ERROR,
                ExporterRegistrationDto.STATUS_DISABLED,
                ExporterRegistrationDto.STATUS_NO_STORAGE);

        for (String status : serverStatuses) {
            assertThat(badgeBlock)
                    .as("exporters.js statusBadge должен содержать статус %s", status)
                    .containsPattern("\\b" + status + "\\s*:");
        }
        assertThat(badgeBlock)
                .as("NO_STORAGE должен рисоваться предупреждающим бейджем, а не серым фолбэком")
                .containsPattern("NO_STORAGE\\s*:\\s*\\{[^}]*badge-warning");
    }

    @Test
    void dashboardJs_mapsEveryExporterStatusIncludingNoStorage() throws IOException {
        String js = readStaticJs("dashboard.js");
        String badgeBlock = extractStatusBadgeBlock(js, "dashboard.js");

        for (String status : List.of("RUNNING", "WAITING", "PAUSED", "ERROR", "IDLE",
                ExporterRegistrationDto.STATUS_NO_STORAGE)) {
            assertThat(badgeBlock)
                    .as("dashboard.js statusBadge должен содержать статус %s", status)
                    .containsPattern("\\b" + status + "\\s*:");
        }
        assertThat(badgeBlock)
                .containsPattern("NO_STORAGE\\s*:\\s*\\{[^}]*badge-warning");
    }

    @Test
    void dashboardJs_sendsXRequestedWithHeaderOnEveryApiStatusFetch() throws IOException {
        String js = readStaticJs("dashboard.js");

        assertThat(js)
                .as("dashboard.js должен определять заголовок X-Requested-With: XMLHttpRequest (#101)")
                .contains("'X-Requested-With': 'XMLHttpRequest'");
        assertThat(js)
                .as("в dashboard.js не должно оставаться голых fetch('/api/status') без заголовков")
                .doesNotContain("fetch('/api/status')");

        Matcher fetchMatcher = Pattern.compile("fetch\\('/api/status',([^)]+)\\)").matcher(js);
        int count = 0;
        while (fetchMatcher.find()) {
            count++;
            assertThat(fetchMatcher.group(1))
                    .as("каждый fetch('/api/status', ...) обязан передавать заголовки XHR")
                    .contains("headers");
        }
        assertThat(count)
                .as("ожидается два запроса /api/status (начальная загрузка и опрос)")
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void exportersUi_offersRetryButtonForFailingExportersAndRemovesDeadStopDialog() throws IOException {
        String js = readStaticJs("exporters.js");
        String html = readStaticTemplate("exporters.html");

        assertThat(js)
                .as("отказавший экспортёр должен получать кнопку .btn-start с data-key (#111)")
                .contains("renderFailureItem")
                .contains("btn-start")
                .contains("retryBroughtForward")
                .contains("DIRECT_REFUSAL_MESSAGES");
        assertThat(js)
                .as("мёртвый обработчик диалога остановки должен быть удалён (#111)")
                .doesNotContain("stopExporterDialog")
                .doesNotContain("confirmStop");
        assertThat(html)
                .as("мёртвый диалог остановки должен быть удалён из шаблона (#111)")
                .doesNotContain("stopExporterDialog");
    }

    @Test
    void bothScreens_renderFailureSinceAndConsecutiveFailures() throws IOException {
        String dashboardJs = readStaticJs("dashboard.js");
        String exportersJs = readStaticJs("exporters.js");

        assertThat(dashboardJs)
                .as("дашборд должен показывать время начала отказа и число попыток (#98)")
                .contains("failureSince")
                .contains("consecutiveFailures");
        assertThat(exportersJs)
                .as("страница экспортёров должна показывать время начала отказа и число попыток (#98)")
                .contains("failure.since")
                .contains("failure.consecutiveFailures");
    }

    @Test
    void dashboardJs_formatsLastExportOnClientAndRefreshesWithoutFetch() throws IOException {
        String dashboardJs = readStaticJs("dashboard.js");

        assertThat(dashboardJs)
                .as("dashboard.js должен разбирать ISO-8601 lastExport на клиенте и сортировать его как дату (#81)")
                .contains("dateFields = { lastExport: true }")
                .contains("createLastExportElement")
                .contains("parseTimestampMs")
                .contains("formatRelativeTime")
                .contains("toLocaleString('ru-RU')")
                .contains("setInterval(refreshLastExportCells, 1000)");
        assertThat(dashboardJs)
                .as("dashboard.js не должен вставлять сырое поле lastExport напрямую в ячейку (#81)")
                .doesNotContain("exp.lastExport || ''");
    }

    private static String readStaticTemplate(String fileName) throws IOException {
        String resource = "/templates/" + fileName;
        try (InputStream in = StaticUiContractTest.class.getResourceAsStream(resource)) {
            assertThat(in).as("шаблон %s должен быть в classpath", resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String extractStatusBadgeBlock(String js, String fileName) {
        Matcher matcher = STATUS_BADGE_BLOCK.matcher(js);
        assertThat(matcher.find())
                .as("в %s должна быть карта statusBadge", fileName)
                .isTrue();
        return matcher.group(1);
    }

    private static String readStaticJs(String fileName) throws IOException {
        String resource = "/static/js/" + fileName;
        try (InputStream in = StaticUiContractTest.class.getResourceAsStream(resource)) {
            assertThat(in).as("ресурс %s должен быть в classpath", resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
