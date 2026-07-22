package com.onec.log.server.controller;

import com.onec.log.server.audit.AuditLogger;
import com.onec.log.server.dto.StorageDto;
import com.onec.log.server.service.StorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.security.Principal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StorageControllerTest {

    @Mock
    private StorageService storageService;

    @Mock
    private AuditLogger auditLogger;

    private StorageController controller;

    @BeforeEach
    void setUp() {
        controller = new StorageController(storageService, auditLogger);
    }

    @Test
    void list_returnsAllStorages() {
        var storages = List.of(
                StorageDto.builder().id("ch-1").type("clickhouse").name("CH").build(),
                StorageDto.builder().id("es-1").type("elasticsearch").name("ES").build()
        );
        when(storageService.findAll()).thenReturn(storages);

        List<StorageDto> result = controller.list();

        assertEquals(2, result.size());
        verify(storageService).findAll();
    }

    @Test
    void get_returnsStorageWhenFound() {
        var dto = StorageDto.builder().id("ch-1").type("clickhouse").name("CH").build();
        when(storageService.findById("ch-1")).thenReturn(Optional.of(dto));

        ResponseEntity<StorageDto> response = controller.get("ch-1");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("CH", response.getBody().getName());
    }

    @Test
    void get_returns404WhenNotFound() {
        when(storageService.findById("nonexistent")).thenReturn(Optional.empty());

        ResponseEntity<StorageDto> response = controller.get("nonexistent");

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    void save_delegatesToServiceAndAudits() {
        var input = StorageDto.builder().type("clickhouse").name("test").url("jdbc:clickhouse://host").build();
        var saved = StorageDto.builder().id("ch-abc").type("clickhouse").name("test").url("jdbc:clickhouse://host").build();
        when(storageService.save(input)).thenReturn(saved);

        StorageDto result = controller.save(input, null, null);

        assertEquals("ch-abc", result.getId());
        verify(storageService).save(input);
        verify(auditLogger).logSuccess(null, null, "SAVE_STORAGE", "ch-abc");
    }

    @Test
    void delete_delegatesToServiceAndAudits() {
        when(storageService.delete("ch-1")).thenReturn(true);

        ResponseEntity<Void> response = controller.delete("ch-1", null, null);

        assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
        verify(storageService).delete("ch-1");
        verify(auditLogger).logSuccess(null, null, "DELETE_STORAGE", "ch-1");
    }

    @Test
    void delete_returns404WhenNotFound() {
        when(storageService.delete("nonexistent")).thenReturn(false);

        ResponseEntity<Void> response = controller.delete("nonexistent", null, null);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        verify(auditLogger).logFailure(null, null, "DELETE_STORAGE", "nonexistent", "Storage not found");
    }

    @Test
    void testConnection_successAuditsSuccess() {
        var result = StorageDto.builder().id("ch-1").status("CONNECTED").build();
        when(storageService.testConnection("ch-1")).thenReturn(result);

        StorageDto response = controller.testConnection("ch-1", null, null);

        assertEquals("CONNECTED", response.getStatus());
        verify(auditLogger).logSuccess(null, null, "TEST_CONNECTION", "ch-1");
    }

    @Test
    void testConnection_errorAuditsFailure() {
        var result = StorageDto.builder().id("ch-1").status("ERROR").lastError("Connection refused").build();
        when(storageService.testConnection("ch-1")).thenReturn(result);

        StorageDto response = controller.testConnection("ch-1", null, null);

        assertEquals("ERROR", response.getStatus());
        verify(auditLogger).logFailure(null, null, "TEST_CONNECTION", "ch-1", "Connection refused");
    }

    @Test
    void save_withPrincipal_auditsWithPrincipalAndRequest() {
        var principal = mock(Principal.class);
        var httpRequest = mock(HttpServletRequest.class);
        var input = StorageDto.builder().type("clickhouse").name("test").url("jdbc:clickhouse://host").build();
        var saved = StorageDto.builder().id("ch-xyz").type("clickhouse").name("test").url("jdbc:clickhouse://host").build();
        when(storageService.save(input)).thenReturn(saved);

        StorageDto result = controller.save(input, principal, httpRequest);

        assertEquals("ch-xyz", result.getId());
        verify(auditLogger).logSuccess(principal, httpRequest, "SAVE_STORAGE", "ch-xyz");
    }

    @Test
    void save_onException_auditsFailureAndRethrows() {
        var principal = mock(Principal.class);
        var httpRequest = mock(HttpServletRequest.class);
        var input = StorageDto.builder().type("clickhouse").name("bad-storage").url("invalid").build();
        when(storageService.save(input)).thenThrow(new RuntimeException("Validation failed"));

        assertThrows(RuntimeException.class, () -> controller.save(input, principal, httpRequest));

        verify(auditLogger).logFailure(principal, httpRequest, "SAVE_STORAGE", "bad-storage", "Validation failed");
    }

    @Test
    void delete_onException_auditsFailureAndRethrows() {
        var principal = mock(Principal.class);
        var httpRequest = mock(HttpServletRequest.class);
        when(storageService.delete("nonexistent")).thenThrow(new RuntimeException("IO error"));

        assertThrows(RuntimeException.class, () -> controller.delete("nonexistent", principal, httpRequest));

        verify(auditLogger).logFailure(principal, httpRequest, "DELETE_STORAGE", "nonexistent", "IO error");
    }
}
