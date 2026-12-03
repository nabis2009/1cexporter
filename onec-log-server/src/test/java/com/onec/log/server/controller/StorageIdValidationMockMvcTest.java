package com.onec.log.server.controller;

import com.onec.log.manager.ExportersManager;
import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.ExporterRegistrationDto;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.ExporterRegistryService;
import com.onec.log.server.service.RegistrationStatusService;
import com.onec.log.server.service.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Идентификатор хранилища с {@code '|'} обязан отвергаться на границе запроса, а не позже.
 *
 * <p><b>Почему тесты идут через MockMvc, а не зовут контроллер напрямую</b> (как соседние
 * {@code StorageControllerTest} и {@code ExporterControllerTest}): проверяется bean validation,
 * которую запускает Spring MVC на {@code @Valid @RequestBody}. Прямой вызов метода её не выполняет
 * вовсе, и тест был бы зелёным при любой реализации.
 *
 * <p><b>Почему ассерт на код ответа сам по себе ничего не доказывает.</b> На путях
 * {@code /api/exporters/*} 400 приходит и без констрейнта: {@code validateStoragesExist} отвергает
 * несуществующий идентификатор, а {@code catch (Exception)} в контроллере заворачивает вообще всё в
 * {@code BAD_REQUEST}. Поэтому всё, что может отказать раньше проверяемого места, застаблено
 * успешным, а несущий ассерт — на побочный эффект: запись не должна доехать до реестра.
 */
@ExtendWith(MockitoExtension.class)
class StorageIdValidationMockMvcTest {

    private static final String BAD_ID = "a|b";

    @Mock
    private StorageService storageService;
    @Mock
    private ExporterRegistryService registryService;
    @Mock
    private ExportersManager exportersManager;
    @Mock
    private AuditLogger auditLogger;
    @Mock
    private RegistrationStatusService registrationStatusService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .standaloneSetup(
                        new StorageController(storageService, auditLogger),
                        new ExporterController(Optional.of(exportersManager), registryService,
                                registrationStatusService, storageService, auditLogger))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    /** Хранилище с таким id существует — чтобы {@code validateStoragesExist} не дал чужой 400. */
    private void storageExists() {
        lenient().when(storageService.findById(anyString()))
                .thenReturn(Optional.of(StorageDto.builder().id(BAD_ID).type("clickhouse").name("CH").build()));
    }

    @Test
    void saveStorage_idWithSeparator_isRejectedBeforeItReachesTheService() throws Exception {
        mockMvc.perform(post("/api/storages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"id\":\"" + BAD_ID + "\",\"type\":\"clickhouse\",\"name\":\"CH\"}"))
                .andExpect(status().isBadRequest());

        verify(storageService, never()).save(any());
    }

    @Test
    void addDirectExporter_storageIdWithSeparator_neverReachesTheRegistry() throws Exception {
        storageExists();
        lenient().when(registryService.save(any()))
                .thenReturn(ExporterRegistrationDto.builder().id("reg-1").build());

        mockMvc.perform(post("/api/exporters/direct")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\":\"/opt/cluster\",\"name\":\"DB1\","
                                + "\"storageIds\":[\"" + BAD_ID + "\"],\"enabled\":false}"))
                .andExpect(status().isBadRequest());

        // Несущий ассерт: при enabled=false менеджер не вызывается вовсе, ExporterKey не бросает,
        // и без констрейнта запись спокойно ложится в exporters.json — чтобы споткнуться о неё
        // на следующем старте, в ExporterAutoStarter.
        verify(registryService, never()).save(any());
    }

    @Test
    void addClstFolder_storageIdWithSeparator_neverReachesTheRegistry() throws Exception {
        storageExists();
        lenient().when(registryService.save(any()))
                .thenReturn(ExporterRegistrationDto.builder().id("reg-1").build());

        mockMvc.perform(post("/api/exporters/folders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"folder\":\"/opt/cluster\","
                                + "\"storageIds\":[\"" + BAD_ID + "\"],\"enabled\":false}"))
                .andExpect(status().isBadRequest());

        verify(registryService, never()).save(any());
    }

    @Test
    void updateExporter_storageIdWithSeparator_neverReachesTheRegistry() throws Exception {
        storageExists();
        ExporterRegistrationDto existing = ExporterRegistrationDto.builder()
                .id("reg-1").type("direct").path("/opt/cluster").name("DB1")
                .storageIds(List.of("s1")).enabled(false).build();
        lenient().when(registryService.findById("reg-1")).thenReturn(Optional.of(existing));
        lenient().when(registryService.updateAtomically(anyString(), any()))
                .thenReturn(Optional.of(existing));

        mockMvc.perform(put("/api/exporters/reg-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"direct\",\"path\":\"/opt/cluster\",\"name\":\"DB1\","
                                + "\"storageIds\":[\"" + BAD_ID + "\"],\"enabled\":false}"))
                .andExpect(status().isBadRequest());

        // PUT — единственный путь, где запись безусловна: updateAtomically стоит до попытки
        // поднять экспортёр, а та глотает отказ своим catch. Значение enabled роли не играет.
        verify(registryService, never()).updateAtomically(anyString(), any());
    }
}
