package com.onec.log.server.controller;

import com.onec.log.manager.ExportersManager;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.ExporterActionRequest;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.ExporterRegistryService;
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
        controller = new ExporterController(Optional.of(manager), registryService, storageService, auditLogger);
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
        when(manager.getActiveExporters()).thenReturn(java.util.Set.of(CLUSTER_BAK + "/ib1|s1"));

        List<ExporterRegistrationDto> listed = controller.list();

        assertEquals("REGISTERED", listed.getFirst().getStatus(),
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

    @Test
    void list_reportsSuppressedKeys() {
        String key = CLUSTER + "/ib1|s1";
        saveFolder(CLUSTER, "s1", List.of(key));
        when(manager.getActiveExporters()).thenReturn(java.util.Set.of());

        List<ExporterRegistrationDto> listed = controller.list();

        assertEquals(List.of(key), listed.getFirst().getSuppressedKeys());
        assertFalse(listed.isEmpty());
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────

    private ExporterRegistrationDto saveFolder(String folder, String storageId) {
        return saveFolder(folder, storageId, List.of());
    }

    private ExporterRegistrationDto saveFolder(String folder, String storageId, List<String> suppressed) {
        return registryService.save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder(folder)
                .mask(".*")
                .template("[IBNAME]")
                .storageIds(List.of(storageId))
                .suppressedKeys(suppressed)
                .build());
    }

    private static ExporterActionRequest request(String key) {
        return new ExporterActionRequest(key);
    }
}
