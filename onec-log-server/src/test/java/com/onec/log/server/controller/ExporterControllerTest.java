package com.onec.log.server.controller;

import com.onec.log.manager.DirectStartResult;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.AddDirectExporterRequest;
import com.onec.log.server.dto.ExporterActionRequest;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.ExporterRegistrationResponse;
import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.ExportStatusService;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.RegistrationStatusService;
import com.onec.log.server.service.StorageService;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Проверки жизненного цикла подавления вокруг {@code /stop} и {@code /start}.
 *
 * <p>Реестр здесь настоящий, а не мок: половина проверок — про то, что подавление легло в нужную
 * регистрацию и пережило запись на диск, а мок реестра это как раз и скрыл бы.
 */
class ExporterControllerTest {

    private static final String CLUSTER = "/opt/cluster";
    private static final String CLUSTER_BAK = "/opt/cluster-bak";

    @TempDir
    Path tempDir;

    private ExporterRegistryService registryService;
    private ExportersManager manager;
    private StorageService storageService;
    private AuditLogger auditLogger;
    private ExportStatusService statusService;
    private ExporterController controller;

    @BeforeEach
    void setUp() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        registryService = new ExporterRegistryService(properties);
        manager = mock(ExportersManager.class);
        storageService = mock(StorageService.class);
        auditLogger = mock(AuditLogger.class);
        lenient().when(storageService.findById(anyString()))
                .thenReturn(Optional.of(StorageDto.builder().id("s1").type("clickhouse").name("CH").build()));
        statusService = mock(ExportStatusService.class);
        givenStatusRows();
        controller = new ExporterController(Optional.of(manager), registryService,
                new RegistrationStatusService(registryService, statusService), storageService, auditLogger);
    }

    // ── /stop ──────────────────────────────────────────────────────────────────────────────────

    @Test
    void stop_persistsSuppressionIntoOwningRegistration() {
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1");
        String key = CLUSTER + "/ib1|s1";

        ResponseEntity<Map<String, Object>> response = controller.stopExporter(request(key), null, null);

        verify(manager).suppressExporter(key);
        assertEquals(true, response.getBody().get("persisted"));
        assertEquals(List.of(key), registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void stop_suppressesBeforeStopping() {
        saveFolder(CLUSTER, "s1");
        String key = CLUSTER + "/ib1|s1";

        controller.stopExporter(request(key), null, null);

        // Иначе между остановкой и подавлением успевает пройти тик ревайвала и поднять экспортёр
        // обратно ещё до конца обработки запроса.
        InOrder inOrder = inOrder(manager);
        inOrder.verify(manager).suppressExporter(key);
        inOrder.verify(manager).stopExporterByKey(key);
    }

    @Test
    void stop_plainPathIsStoredAsPath() {
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1");
        String path = CLUSTER + "/ib1";

        controller.stopExporter(request(path), null, null);

        // Разворачивать путь в набор композитных ключей нельзя: storageId, добавленный позже,
        // оказался бы неподавленным, хотя оператор останавливал путь целиком.
        verify(manager).suppressExporter(path);
        assertEquals(List.of(path), registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void stop_keyWithoutRegistration_reportsNotPersisted() {
        String key = "/opt/from-config-json/ib1|s1";

        ResponseEntity<Map<String, Object>> response = controller.stopExporter(request(key), null, null);

        // Экспортёры из config.json в exporters.json не представлены — подавление умрёт с процессом,
        // и это должно быть видно в ответе, а не выясняться после рестарта.
        verify(manager).suppressExporter(key);
        assertEquals(false, response.getBody().get("persisted"));
    }

    @Test
    void stop_keyFromSiblingFolder_doesNotLandInPrefixRegistration() {
        ExporterRegistrationDto cluster = saveFolder(CLUSTER, "s1");
        ExporterRegistrationDto bak = saveFolder(CLUSTER_BAK, "s1");
        String key = CLUSTER_BAK + "/ib1|s1";

        controller.stopExporter(request(key), null, null);

        assertEquals(List.of(), registryService.findById(cluster.getId()).orElseThrow().getSuppressedKeys(),
                "ключ из cluster-bak не должен попадать в регистрацию cluster по строковому префиксу");
        assertEquals(List.of(key), registryService.findById(bak.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void stop_keyFromSiblingFolderWithoutItsOwnRegistration_isNotAttributedToPrefix() {
        // Отдельно от предыдущего теста: там регистрация cluster-bak существует, и правило «самая
        // длинная папка» само уводит ключ куда надо даже при строковом startsWith. Граница каталога
        // видна только здесь — когда соседней регистрации нет и промах приводит к записи в чужую.
        ExporterRegistrationDto cluster = saveFolder(CLUSTER, "s1");
        String key = CLUSTER_BAK + "/ib1|s1";

        ResponseEntity<Map<String, Object>> response = controller.stopExporter(request(key), null, null);

        assertEquals(List.of(), registryService.findById(cluster.getId()).orElseThrow().getSuppressedKeys(),
                "ключ из cluster-bak не принадлежит регистрации cluster");
        assertEquals(false, response.getBody().get("persisted"),
                "владельца у ключа нет, и это должно быть видно в ответе");
    }

    @Test
    void list_siblingFolderExporter_doesNotMakeRegistrationLookRunning() {
        saveFolder(CLUSTER, "s1");
        givenStatusRows(row(CLUSTER_BAK + "/ib1|s1", "RUNNING"));

        List<ExporterRegistrationResponse> listed = controller.list();

        assertEquals("REGISTERED", listed.getFirst().registration().getStatus(),
                "экспортёр из cluster-bak не делает регистрацию cluster активной");
    }

    @Test
    void stop_keyInNestedFolder_goesToTheLongestMatchingRegistration() {
        ExporterRegistrationDto outer = saveFolder(CLUSTER, "s1");
        ExporterRegistrationDto inner = saveFolder(CLUSTER + "/prod", "s1");
        String key = CLUSTER + "/prod/ib1|s1";

        controller.stopExporter(request(key), null, null);

        // Обе регистрации матчатся корректно; без правила «самая длинная папка» результат зависел бы
        // от порядка записей в exporters.json.
        assertEquals(List.of(key), registryService.findById(inner.getId()).orElseThrow().getSuppressedKeys());
        assertEquals(List.of(), registryService.findById(outer.getId()).orElseThrow().getSuppressedKeys());
    }

    /**
     * #99: одна папка зарегистрирована дважды с разными хранилищами. Остановка ложится в ту
     * регистрацию, к которой привязано хранилище ключа, и правка соседней её не снимает.
     *
     * <p>Идентификаторы заданы явно. При правиле «только по пути» обе регистрации матчатся с равной
     * длиной папки, и исход решает порядок {@code ConcurrentHashMap}, то есть хеши идентификаторов:
     * с этими чужая регистрация идёт первой, и старое правило записывает подавление в неё. Дальше
     * её PUT выбрасывает ключ с чужим {@code s2} и снимает подавление в менеджере — ревайвал поднял
     * бы экспортёр, который оператор остановил явно.
     */
    @Test
    void stop_sameFolderSecondStorage_landsInItsRegistration_andSurvivesAnEditOfTheSibling() {
        ExporterRegistrationDto first = saveFolder("reg-s1", CLUSTER, "s1", List.of());
        ExporterRegistrationDto second = saveFolder("reg-s2", CLUSTER, "s2", List.of());
        String key = CLUSTER + "/ib1|s2";

        controller.stopExporter(request(key), null, null);

        assertEquals(List.of(key), suppressedOf(second), "подавление принадлежит регистрации хранилища s2");
        assertEquals(List.of(), suppressedOf(first), "регистрация хранилища s1 этот экспортёр не заводила");

        controller.update(first.getId(), first.toBuilder().mask("db.*").build(), null, null);

        verify(manager, never()).resumeExporter(key);
        assertEquals(List.of(key), suppressedOf(second), "правка соседней регистрации не снимает чужую остановку");
    }

    // ── /start ─────────────────────────────────────────────────────────────────────────────────

    @Test
    void start_liftsSuppressionInRegistryAndStartsOnlyThatKey() {
        String key = CLUSTER + "/ib1|s1";
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1", List.of(key));
        when(manager.startExporterByKey(key)).thenReturn(1);

        ResponseEntity<Map<String, Object>> response = controller.startExporter(request(key), null, null);

        verify(manager).startExporterByKey(key);
        verify(manager, never()).addClstFolder(any(), anyList(), anyString());
        assertEquals(true, response.getBody().get("started"));
        assertEquals(List.of(), registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    /**
     * Явный старт снимает паузу повторной попытки до подъёма (#87): иначе экспортёр, чей цикл
     * вышел, так и не поднялся бы до её конца, — порядок вызовов и есть поведение.
     */
    @Test
    void start_bringsThePendingRetryForwardBeforeStarting() {
        String key = CLUSTER + "/ib1|s1";
        saveFolder(CLUSTER, "s1", List.of(key));
        when(manager.startExporterByKey(key)).thenReturn(1);

        ResponseEntity<Map<String, Object>> response = controller.startExporter(request(key), null, null);

        var order = inOrder(manager);
        order.verify(manager).bringRetryForward(key);
        order.verify(manager).startExporterByKey(key);
        assertEquals("Exporter started", response.getBody().get("message"));
        assertEquals(false, response.getBody().get("retryBroughtForward"),
                "у поднятого заново цикла ускорять было нечего");
    }

    /**
     * Живой цикл, ждущий паузу, нового цикла не получает, но повтор ускорен: ответ обязан сказать
     * это, а не «ничего не запущено».
     */
    @Test
    void start_ofAnExporterWaitingForItsRetryPause_saysTheRetryWasBroughtForward() {
        String key = CLUSTER + "/ib1|s1";
        saveFolder(CLUSTER, "s1", List.of());
        when(manager.bringRetryForward(key)).thenReturn(1);
        when(manager.startExporterByKey(key)).thenReturn(0);

        ResponseEntity<Map<String, Object>> response = controller.startExporter(request(key), null, null);

        assertEquals(false, response.getBody().get("started"));
        assertEquals(true, response.getBody().get("retryBroughtForward"),
                "UI отличает ускоренный повтор от неудачи по полю, а не по тексту");
        assertEquals("Exporter was waiting for its retry pause; the retry was brought forward",
                response.getBody().get("message"));
    }

    @Test
    void start_plainPath_liftsCompositeSuppressionsToo() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1", List.of(path + "|s1", path + "|s2"));

        controller.startExporter(request(path), null, null);

        // Зеркалит ExportersManager.resumeExporter: иначе ключ остался бы подавленным на диске при
        // снятом подавлении в памяти и вернулся бы после рестарта.
        assertEquals(List.of(), registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void start_compositeKeyWhileWholePathSuppressed_isRefused() {
        String path = CLUSTER + "/ib1";
        saveFolder(CLUSTER, "s1", List.of(path));
        when(manager.getSuppressedKeys()).thenReturn(java.util.Set.of(path));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.startExporter(request(path + "|s1"), null, null));

        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        verify(manager, never()).startExporterByKey(anyString());
    }

    @Test
    void start_directRegistration_goesThroughAddDirectExporter() {
        String path = "/opt/ib-direct";
        ExporterRegistrationDto reg = registryService.save(ExporterRegistrationDto.builder()
                .type("direct").path(path).name("DB1").storageIds(List.of("s1"))
                .suppressedKeys(List.of(path + "|s1")).build());
        when(manager.addDirectExporter(anyString(), anyString(), anyList())).thenReturn(true);

        controller.startExporter(request(path + "|s1"), null, null);

        // У прямой регистрации нет ни watcher'а, ни привязки — искать инфобазу в них бессмысленно.
        verify(manager).resumeExporter(path + "|s1");
        verify(manager).addDirectExporter(path, "DB1", List.of("s1"));
        verify(manager, never()).startExporterByKey(anyString());
        assertEquals(List.of(), registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void start_disabledRegistration_isRefused() {
        String path = "/opt/ib-direct";
        ExporterRegistrationDto reg = registryService.save(ExporterRegistrationDto.builder()
                .type("direct").path(path).name("DB1").storageIds(List.of("s1"))
                .enabled(false)
                .suppressedKeys(List.of(path + "|s1")).build());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.startExporter(request(path + "|s1"), null, null));

        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        // Поднять его сейчас можно было бы, но автостарт выключенные регистрации пропускает, и после
        // рестарта экспортёр не вернулся бы. Подавление тоже не должно сняться: иначе отказ оставил
        // бы за собой изменённое состояние.
        verify(manager, never()).addDirectExporter(anyString(), anyString(), anyList());
        verify(manager, never()).startExporterByKey(anyString());
        assertEquals(List.of(path + "|s1"),
                registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
    }

    @Test
    void start_keyWithoutRegistration_reportsNotPersisted() {
        ResponseEntity<Map<String, Object>> response =
                controller.startExporter(request("/opt/from-config-json/ib1|s1"), null, null);

        assertEquals(false, response.getBody().get("persisted"));
    }

    // ── update / delete ────────────────────────────────────────────────────────────────────────

    @Test
    void update_dropsSuppressedKeysWhoseStorageIsNoLongerBound() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1", List.of(path + "|s1", path + "|s2"));

        ExporterRegistrationDto dto = reg.toBuilder().storageIds(List.of("s1")).build();
        controller.update(reg.getId(), dto, null, null);

        // Ключ на выбывший storage остался бы в exporters.json навсегда и молча выстрелил бы, когда
        // storage вернут с тем же id.
        assertEquals(List.of(path + "|s1"),
                registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
        verify(manager).resumeExporter(path + "|s2");
    }

    @Test
    void update_keepsSurvivingSuppressionsAndDoesNotSuppressAnything() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1", List.of(path + "|s1"));

        controller.update(reg.getId(), reg.toBuilder().mask("db.*").build(), null, null);

        assertEquals(List.of(path + "|s1"),
                registryService.findById(reg.getId()).orElseThrow().getSuppressedKeys());
        // update останавливает экспортёры, чтобы пересоздать их, — но подавлять не имеет права:
        // иначе следующий же старт в том же запросе не сработал бы.
        verify(manager, never()).suppressExporter(anyString());
    }

    @Test
    void delete_liftsSuppressionAndDoesNotSuppress() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto reg = saveFolder(CLUSTER, "s1", List.of(path + "|s1"));

        controller.delete(reg.getId(), null, null);

        verify(manager).resumeExporter(path + "|s1");
        verify(manager, never()).suppressExporter(anyString());
        assertTrue(registryService.findById(reg.getId()).isEmpty());
    }

    // ── #100: прямая регистрация останавливает только свои пары (path, storageId) ──────────────

    @Test
    void update_directRegistration_stopsOnlyItsOwnStorageKeys_notSiblingRegistration() {
        String path = "/opt/ib-shared";
        ExporterRegistrationDto first = saveDirect("d1", path, "DB1", List.of("s1"), List.of());
        saveDirect("d2", path, "DB1", List.of("s2"), List.of());

        controller.update(first.getId(), first.toBuilder().name("DB1-renamed").build(), null, null);

        verify(manager).stopExporterByKey(path + "|s1");
        verify(manager, never()).stopExporterByKey(path);
        verify(manager, never()).stopExporterByKey(path + "|s2");
    }

    @Test
    void delete_directRegistration_stopsOnlyItsOwnStorageKeys_notSiblingRegistration() {
        String path = "/opt/ib-shared";
        ExporterRegistrationDto first = saveDirect("d1", path, "DB1", List.of("s1", "s2"), List.of());
        saveDirect("d2", path, "DB1", List.of("s3"), List.of());

        controller.delete(first.getId(), null, null);

        verify(manager).stopExporterByKey(path + "|s1");
        verify(manager).stopExporterByKey(path + "|s2");
        verify(manager, never()).stopExporterByKey(path);
        verify(manager, never()).stopExporterByKey(path + "|s3");
    }

    @Test
    void delete_legacyDirectRegistrationWithoutStorages_stopsByBarePath() {
        String path = "/opt/ib-legacy";
        ExporterRegistrationDto legacy = saveDirect("d-legacy", path, "LegacyDB", List.of(), List.of());

        controller.delete(legacy.getId(), null, null);

        verify(manager).stopExporterByKey(path);
    }

    // ── #102: голый путь в /stop и /start покрывает все регистрации области пути ───────────────

    @Test
    void stop_plainPathCoveredByTwoFolders_persistsInBothAndSurvivesDeleteOfFirst() {
        assertPlainPathStopSurvivesDeleteOfHolder("f1", "f2");
    }

    @Test
    void stop_plainPathCoveredByTwoFolders_persistsInBothAndSurvivesDeleteOfFirst_reverseIds() {
        assertPlainPathStopSurvivesDeleteOfHolder("f2", "f1");
    }

    private void assertPlainPathStopSurvivesDeleteOfHolder(String firstId, String secondId) {
        ExporterRegistrationDto first = saveFolder(firstId, CLUSTER, "s1", List.of());
        ExporterRegistrationDto second = saveFolder(secondId, CLUSTER, "s2", List.of());
        String path = CLUSTER + "/ib1";

        ResponseEntity<Map<String, Object>> stopResponse = controller.stopExporter(request(path), null, null);

        assertEquals(true, stopResponse.getBody().get("persisted"));
        assertEquals(List.of(path), suppressedOf(first));
        assertEquals(List.of(path), suppressedOf(second));

        controller.delete(first.getId(), null, null);

        // Вторая регистрация продолжает держать подавление пути — в памяти его снимать нельзя.
        verify(manager, never()).resumeExporter(path);
        assertEquals(List.of(path), suppressedOf(second));

        // Когда удалена и последняя регистрация-держатель, запрет в памяти снимается.
        controller.delete(second.getId(), null, null);
        verify(manager).resumeExporter(path);
    }

    @Test
    void start_plainPathCoveredByTwoFolders_liftsCompositeSuppressionsInBoth() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto first = saveFolder("f1", CLUSTER, "s1", List.of(path + "|s1"));
        ExporterRegistrationDto second = saveFolder("f2", CLUSTER, "s2", List.of(path + "|s2"));
        when(manager.startExporterByKey(path)).thenReturn(2);

        ResponseEntity<Map<String, Object>> response = controller.startExporter(request(path), null, null);

        assertEquals(true, response.getBody().get("persisted"));
        assertEquals(true, response.getBody().get("started"));
        assertEquals(List.of(), suppressedOf(first));
        assertEquals(List.of(), suppressedOf(second));
    }

    @Test
    void start_plainPathWhenAnyCoveringRegistrationIsDisabled_isRefusedInAnyOrder() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto enabled = registryService.save(ExporterRegistrationDto.builder()
                .id("reg-a").type("folder").folder(CLUSTER).storageIds(List.of("s1"))
                .enabled(true).suppressedKeys(List.of(path + "|s1")).build());
        ExporterRegistrationDto disabled = registryService.save(ExporterRegistrationDto.builder()
                .id("reg-z").type("folder").folder(CLUSTER).storageIds(List.of("s2"))
                .enabled(false).suppressedKeys(List.of(path + "|s2")).build());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.startExporter(request(path), null, null));

        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        verify(manager, never()).startExporterByKey(anyString());
        assertEquals(List.of(path + "|s1"), suppressedOf(enabled));
        assertEquals(List.of(path + "|s2"), suppressedOf(disabled));
    }

    @Test
    void start_plainPathWithDirectAndFolderRegistrations_startsBothAndClearsBoth() {
        String path = CLUSTER + "/ib1";
        ExporterRegistrationDto folder = saveFolder("f1", CLUSTER, "s1", List.of(path + "|s1"));
        ExporterRegistrationDto direct = saveDirect("d1", path, "DB1", List.of("s2"), List.of(path + "|s2"));
        when(manager.addDirectExporter(path, "DB1", List.of("s2"))).thenReturn(true);
        when(manager.startExporterByKey(path)).thenReturn(1);

        ResponseEntity<Map<String, Object>> response = controller.startExporter(request(path), null, null);

        verify(manager).addDirectExporter(path, "DB1", List.of("s2"));
        verify(manager).startExporterByKey(path);
        assertEquals(2, response.getBody().get("exportersStarted"));
        assertEquals(List.of(), suppressedOf(folder));
        assertEquals(List.of(), suppressedOf(direct));
    }

    @Test
    void list_reportsSuppressedKeys() {
        String key = CLUSTER + "/ib1|s1";
        saveFolder(CLUSTER, "s1", List.of(key));

        List<ExporterRegistrationResponse> listed = controller.list();

        assertEquals(List.of(key), listed.getFirst().registration().getSuppressedKeys());
        assertFalse(listed.isEmpty());
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    // ── /direct (#108) ────────────────────────────────────────────────────────────────────────

    @Test
    void addDirect_distinguishesRetryPausedAndOtherRefusalReasons() {
        String path = "/opt/ib-direct";
        var req = new AddDirectExporterRequest(path, "DB1", List.of("s1"), true);

        when(manager.addDirectExporterWithOutcome(path, "DB1", List.of("s1")))
                .thenReturn(new DirectStartResult(0, DirectStartResult.Outcome.RETRY_PAUSED));

        ResponseEntity<Map<String, Object>> pausedResp = controller.addDirectExporter(req, null, null);
        assertEquals(false, pausedResp.getBody().get("started"));
        assertEquals("RETRY_PAUSED", pausedResp.getBody().get("reason"));
        assertTrue(pausedResp.getBody().get("message").toString().contains("retry pause"));

        when(manager.addDirectExporterWithOutcome(path, "DB1", List.of("s1")))
                .thenReturn(new DirectStartResult(0, DirectStartResult.Outcome.SUPPRESSED));

        ResponseEntity<Map<String, Object>> suppressedResp = controller.addDirectExporter(req, null, null);
        assertEquals(false, suppressedResp.getBody().get("started"));
        assertEquals("SUPPRESSED", suppressedResp.getBody().get("reason"));

        when(manager.addDirectExporterWithOutcome(path, "DB1", List.of("s1")))
                .thenReturn(new DirectStartResult(0, DirectStartResult.Outcome.LOG_NOT_FOUND));

        ResponseEntity<Map<String, Object>> logNotFoundResp = controller.addDirectExporter(req, null, null);
        assertEquals("LOG_NOT_FOUND", logNotFoundResp.getBody().get("reason"));

        var disabledReq = new AddDirectExporterRequest(path, "DB1", List.of("s1"), false);
        ResponseEntity<Map<String, Object>> disabledResp = controller.addDirectExporter(disabledReq, null, null);
        assertEquals(false, disabledResp.getBody().get("started"));
        assertEquals("DISABLED", disabledResp.getBody().get("reason"));

        when(manager.addDirectExporterWithOutcome(path, "DB1", List.of("s1")))
                .thenReturn(new DirectStartResult(1, DirectStartResult.Outcome.STARTED));
        ResponseEntity<Map<String, Object>> startedResp = controller.addDirectExporter(req, null, null);
        assertEquals(true, startedResp.getBody().get("started"));
        assertEquals("Exporter started", startedResp.getBody().get("message"));
    }

    private ExporterRegistrationDto saveFolder(String folder, String storageId) {
        return saveFolder(folder, storageId, List.of());
    }

    private ExporterRegistrationDto saveFolder(String folder, String storageId, List<String> suppressed) {
        return saveFolder(null, folder, storageId, suppressed);
    }

    private ExporterRegistrationDto saveFolder(String id, String folder, String storageId, List<String> suppressed) {
        return registryService.save(ExporterRegistrationDto.builder()
                .id(id)
                .type("folder")
                .folder(folder)
                .mask(".*")
                .template("[IBNAME]")
                .storageIds(List.of(storageId))
                .suppressedKeys(suppressed)
                .build());
    }

    private ExporterRegistrationDto saveDirect(String id, String path, String name,
                                               List<String> storageIds, List<String> suppressed) {
        return registryService.save(ExporterRegistrationDto.builder()
                .id(id)
                .type("direct")
                .path(path)
                .name(name)
                .storageIds(storageIds)
                .suppressedKeys(suppressed)
                .build());
    }

    /** Строки снимка {@code /api/status}, из которых выводится статус регистрации. */
    private void givenStatusRows(ExporterStatusDto... rows) {
        lenient().when(statusService.getStatus()).thenReturn(StatusDto.builder().exporters(List.of(rows)).build());
    }

    private static ExporterStatusDto row(String key, String status) {
        return ExporterStatusDto.builder().key(key).name(key).status(status).build();
    }

    private List<String> suppressedOf(ExporterRegistrationDto registration) {
        return registryService.findById(registration.getId()).orElseThrow().getSuppressedKeys();
    }

    private static ExporterActionRequest request(String key) {
        return new ExporterActionRequest(key);
    }
}
