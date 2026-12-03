package com.onec.log.server.service;

import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.ExporterRegistrationResponse;
import com.onec.log.server.dto.ExporterRegistrationResponse.Failure;
import com.onec.log.server.dto.ExporterStatusDto;
import com.onec.log.server.dto.StatusDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Сводка статуса регистрации по строкам снимка {@code /api/status}.
 *
 * <p>Строки задаются явно — ровно то, что сервис статуса отдал бы на этот пересчёт. Как строки
 * получаются из менеджера, проверяет {@code ExportStatusServiceTest}; здесь — только то, как они
 * сводятся по регистрациям.
 */
class RegistrationStatusServiceTest {

    private static final String CLUSTER = "/opt/cluster";

    @TempDir
    Path tempDir;

    private ExporterRegistryService registryService;
    private ExportStatusService statusService;
    private RegistrationStatusService service;

    @BeforeEach
    void setUp() {
        OnecLogProperties properties = new OnecLogProperties();
        properties.getServer().setExportersFile(tempDir.resolve("exporters.json").toString());
        registryService = new ExporterRegistryService(properties);
        statusService = mock(ExportStatusService.class);
        givenRows();
        service = new RegistrationStatusService(registryService, statusService);
    }

    @Test
    void failureOfOneExporter_makesTheWholeRegistrationError_evenWhenAnotherRuns() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1"));
        givenRows(row(CLUSTER + "/ib1|s1", "OK-DB", "RUNNING", null),
                row(CLUSTER + "/ib2|s1", "BAD-DB", "ERROR", "Storage not found: s1"));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("ERROR");
        assertThat(described.failures())
                .containsExactly(new Failure(CLUSTER + "/ib2|s1", "BAD-DB", "Storage not found: s1"));
    }

    @Test
    void disabledRegistration_isDisabled_evenIfAFailureIsStillReported() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1").toBuilder().enabled(false).build());
        givenRows(row(CLUSTER + "/ib1|s1", "DB", "ERROR", "boom"));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("DISABLED");
        assertThat(described.failures())
                .as("отказы непусты ровно при ERROR")
                .isEmpty();
    }

    @Test
    void exporterWaitingForTheQueue_keepsTheRegistrationRunning() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1"));
        givenRows(row(CLUSTER + "/ib1|s1", "DB", "WAITING", null));

        assertThat(describe(reg).registration().getStatus()).isEqualTo("RUNNING");
    }

    @Test
    void withoutLiveOrFailingExporters_theStoredStatusIsTheFallback() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1").toBuilder().status("NO_STORAGE").build());
        givenRows(row("DB", "DB", "IDLE", null));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus())
                .as("строка простоя ключуется именем базы и регистрацию живой не делает")
                .isEqualTo("NO_STORAGE");
        assertThat(described.failures()).isEmpty();
    }

    @Test
    void failures_areOrderedByDatabaseNameThenByKey() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1", "s2"));
        givenRows(row(CLUSTER + "/ib2|s1", "B", "ERROR", "b"),
                row(CLUSTER + "/ib1|s2", "A", "ERROR", "a2"),
                row(CLUSTER + "/ib1|s1", "A", "ERROR", "a1"));

        assertThat(describe(reg).failures())
                .extracting(Failure::key)
                .containsExactly(CLUSTER + "/ib1|s1", CLUSTER + "/ib1|s2", CLUSTER + "/ib2|s1");
    }

    @Test
    void nestedFolders_innerExportersDoNotMakeTheOuterRegistrationRunning() {
        ExporterRegistrationDto outer = save(folder(CLUSTER, "s1"));
        ExporterRegistrationDto inner = save(folder(CLUSTER + "/prod", "s1"));
        givenRows(row(CLUSTER + "/prod/ib1|s1", "DB", "ERROR", "boom"));

        assertThat(describe(inner).registration().getStatus()).isEqualTo("ERROR");
        assertThat(describe(outer).registration().getStatus())
                .as("экспортёр принадлежит одной регистрации — самой длинной папке")
                .isEqualTo("REGISTERED");
    }

    /**
     * Экспортёр, поднятый из {@code config.json}, собственного хранилища не имеет, и ключ у него —
     * голый путь. Регистрации всегда привязывают хранилища, поэтому такой экспортёр ни одной из них
     * не принадлежит, даже если его путь лежит в зарегистрированной папке.
     */
    @Test
    void exporterWithoutItsOwnStorage_doesNotPaintTheRegistrationOfItsFolder() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1"));
        givenRows(row(CLUSTER + "/ib1", "DB", "ERROR", "boom"));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("REGISTERED");
        assertThat(described.failures()).isEmpty();
    }

    /**
     * Старая прямая регистрация без хранилищ: {@code /start} поднимает её экспортёр голым путём — своего
     * хранилища у него нет. Голый ключ здесь принадлежит регистрации, и её статус обязан это видеть, как
     * видит {@code /stop}, записывающий остановку того же ключа в неё же.
     */
    @Test
    void exporterOfALegacyRegistrationWithoutStorages_paintsThatRegistration() {
        ExporterRegistrationDto reg = save(ExporterRegistrationDto.builder()
                .type("direct")
                .path(CLUSTER + "/ib1")
                .name("DB")
                .status("NO_STORAGE")
                .build());
        givenRows(row(CLUSTER + "/ib1", "DB", "ERROR", "boom"));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("ERROR");
        assertThat(described.failures()).extracting(Failure::key).containsExactly(CLUSTER + "/ib1");
    }

    /**
     * Старая регистрация папки без хранилищ, в отличие от прямой, своих экспортёров не заводит вовсе:
     * автостарт её пропускает, а {@code /start} поднимает только из существующих привязок, среди
     * которых её нет. Голый путь в её папке — экспортёр из {@code config.json}, и его отказ ей чужой.
     */
    @Test
    void exporterFromConfigInsideALegacyFolderWithoutStorages_doesNotPaintThatFolder() {
        ExporterRegistrationDto reg = save(ExporterRegistrationDto.builder()
                .type("folder")
                .folder(CLUSTER)
                .status("NO_STORAGE")
                .build());
        givenRows(row(CLUSTER + "/ib1", "DB", "ERROR", "boom"));

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("NO_STORAGE");
        assertThat(described.failures()).isEmpty();
    }

    /**
     * Обратное к «отказы непусты — значит, ERROR» неверно: несостоявшийся запуск регистрации записан
     * в реестр как {@code ERROR}, а отказа экспортёра за ним нет — экспортёров не завелось вовсе (#97).
     */
    @Test
    void registrationWhoseLaunchDidNotHappen_isErrorWithoutFailures() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1").toBuilder().status("ERROR").build());

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.registration().getStatus()).isEqualTo("ERROR");
        assertThat(described.failures()).isEmpty();
    }

    @Test
    void describeAll_agreesWithDescribe() {
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1"));
        givenRows(row(CLUSTER + "/ib1|s1", "DB", "ERROR", "boom"));

        assertThat(service.describeAll()).containsExactly(describe(reg));
    }

    @Test
    void unknownRegistration_isNotDescribed() {
        assertThat(service.describe("missing")).isEmpty();
    }

    @Test
    void launchFailure_reportsErrorWithReasonAndClearsOnceRemoved() {
        var failureStore = new RegistrationLaunchFailureStore();
        var serviceWithStore = new RegistrationStatusService(
                registryService, statusService, java.util.Optional.of(failureStore));
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1").toBuilder().status("REGISTERED").build());
        failureStore.recordFailure(reg.getId(), CLUSTER, List.of("s1"),
                new com.onec.log.core.exception.ConfigurationException("Cluster folder does not exist: " + CLUSTER));

        ExporterRegistrationResponse failing = serviceWithStore.describe(reg.getId()).orElseThrow();
        assertThat(failing.registration().getStatus()).isEqualTo("ERROR");
        assertThat(failing.failures()).hasSize(1);
        Failure recorded = failing.failures().getFirst();
        assertThat(recorded.key()).isEqualTo(reg.getId());
        assertThat(recorded.databaseName()).isEqualTo(CLUSTER);
        assertThat(recorded.reason())
                .isEqualTo("ConfigurationException: Cluster folder does not exist: " + CLUSTER);
        assertThat(recorded.since()).isNotNull();
        assertThat(recorded.consecutiveFailures()).isEqualTo(1);

        failureStore.clearFailure(reg.getId());
        ExporterRegistrationResponse recovered = serviceWithStore.describe(reg.getId()).orElseThrow();
        assertThat(recovered.registration().getStatus()).isEqualTo("REGISTERED");
        assertThat(recovered.failures()).isEmpty();
    }

    @Test
    void failureMetadata_sinceAndConsecutiveFailuresArePropagatedFromStatusRows() {
        java.time.Instant since = java.time.Instant.parse("2026-09-24T09:05:12Z");
        ExporterRegistrationDto reg = save(folder(CLUSTER, "s1"));
        givenRows(ExporterStatusDto.builder()
                .key(CLUSTER + "/ib1|s1")
                .name("BAD-DB")
                .status("ERROR")
                .lastError("boom")
                .failureSince(since)
                .consecutiveFailures(4)
                .build());

        ExporterRegistrationResponse described = describe(reg);

        assertThat(described.failures())
                .containsExactly(new Failure(CLUSTER + "/ib1|s1", "BAD-DB", "boom", since, 4));
    }

    private ExporterRegistrationResponse describe(ExporterRegistrationDto registration) {
        return service.describe(registration.getId()).orElseThrow();
    }

    private void givenRows(ExporterStatusDto... rows) {
        when(statusService.getStatus()).thenReturn(StatusDto.builder().exporters(List.of(rows)).build());
    }

    private static ExporterStatusDto row(String key, String name, String status, String lastError) {
        return ExporterStatusDto.builder().key(key).name(name).status(status).lastError(lastError).build();
    }

    private ExporterRegistrationDto save(ExporterRegistrationDto registration) {
        return registryService.save(registration);
    }

    private static ExporterRegistrationDto folder(String folder, String... storageIds) {
        return ExporterRegistrationDto.builder()
                .type("folder")
                .folder(folder)
                .mask(".*")
                .template("[IBNAME]")
                .storageIds(List.of(storageIds))
                .build();
    }
}
