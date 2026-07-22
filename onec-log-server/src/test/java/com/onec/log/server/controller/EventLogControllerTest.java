package com.onec.log.server.controller;

import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.server.service.EventLogSearchService;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EventLogControllerTest {

    @Mock
    private EventLogSearchService searchService;

    @Mock
    private HttpServletResponse response;

    @Mock
    private ServletOutputStream outputStream;

    private final JsonMapper objectMapper = JsonMapper.builder().build();

    private EventLogController controller;

    @BeforeEach
    void setUp() {
        controller = new EventLogController(objectMapper, searchService);
    }

    @Test
    void search_shouldReturnPageDto() {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(50)
                .totalPages(0)
                .build();
        when(searchService.search(0, 50, null, null, null, null, null)).thenReturn(pageDto);

        EventLogPageDto result = controller.search(0, 50, null, null, null, null, null);

        assertEquals(0, result.getTotalItems());
        assertEquals(0, result.getPage());
    }

    @Test
    void search_shouldDelegateAllParameters() {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(5)
                .page(1)
                .pageSize(25)
                .totalPages(1)
                .build();
        when(searchService.search(1, 25, "Error", "Module", "Event",
                "2024-01-01T00:00:00", "2024-12-31T23:59:59")).thenReturn(pageDto);

        EventLogPageDto result = controller.search(1, 25, "Error", "Module", "Event",
                "2024-01-01T00:00:00", "2024-12-31T23:59:59");

        assertEquals(5, result.getTotalItems());
        verify(searchService).search(1, 25, "Error", "Module", "Event",
                "2024-01-01T00:00:00", "2024-12-31T23:59:59");
    }

    @Test
    void search_shouldReturn400_onDateTimeParseException() {
        when(searchService.search(0, 50, null, null, null, "bad-date", null))
                .thenThrow(new DateTimeParseException("Invalid 'from' date", "bad-date", 0));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.search(0, 50, null, null, null, "bad-date", null));

        assertEquals(400, exception.getStatusCode().value());
    }

    @Test
    void search_shouldReturn503_onStorageUnavailableException() {
        when(searchService.search(0, 50, null, null, null, null, null))
                .thenThrow(new StorageUnavailableException("Circuit breaker open"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.search(0, 50, null, null, null, null, null));

        assertEquals(503, exception.getStatusCode().value());
    }

    @Test
    void search_shouldReturn504_onStorageTimeoutException() {
        when(searchService.search(0, 50, null, null, null, null, null))
                .thenThrow(new StorageTimeoutException("Query timed out"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.search(0, 50, null, null, null, null, null));

        assertEquals(504, exception.getStatusCode().value());
        assertTrue(exception.getReason().contains("timed out"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void export_shouldReturn504_onStorageTimeoutException() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        doThrow(new StorageTimeoutException("Query timed out"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("json", null, null, null, null, null, response));

        assertEquals(504, exception.getStatusCode().value());
    }

    @Test
    void search_shouldReturn400_onIllegalArgumentException() {
        when(searchService.search(0, 50, "InvalidLevel", null, null, null, null))
                .thenThrow(new IllegalArgumentException("Unknown severity level: 'InvalidLevel'"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.search(0, 50, "InvalidLevel", null, null, null, null));

        assertEquals(400, exception.getStatusCode().value());
    }

    @Test
    void search_shouldReturn500_onStorageException() {
        when(searchService.search(0, 50, null, null, null, null, null))
                .thenThrow(new StorageException("Connection refused"));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.search(0, 50, null, null, null, null, null));

        assertEquals(500, exception.getStatusCode().value());
    }

    @Test
    void export_shouldReturn400_forUnsupportedFormat() {
        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("xml", null, null, null, null, null, response));

        assertEquals(400, exception.getStatusCode().value());
    }

    @SuppressWarnings("unchecked")
    @Test
    void export_shouldWriteJson() throws IOException {
        var entry = EventLogEntryDto.builder()
                .dateTime("2024-01-15T10:30:00")
                .level("Ошибка")
                .build();
        doAnswer(invocation -> {
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(5);
            consumer.accept(List.of(entry));
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));
        when(response.getOutputStream()).thenReturn(outputStream);

        controller.export("json", null, null, null, null, null, response);

        verify(response).setContentType("application/json");
        verify(response).setHeader("Content-Disposition", "attachment; filename=\"events.json\"");
    }

    @SuppressWarnings("unchecked")
    @Test
    void export_shouldWriteCsv() throws IOException {
        var entry = EventLogEntryDto.builder()
                .dateTime("2024-01-15T10:30:00")
                .level("Ошибка")
                .event("TestEvent")
                .module("TestModule")
                .user("Admin")
                .status("Зафиксирована")
                .comment("Test")
                .build();
        doAnswer(invocation -> {
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(5);
            consumer.accept(List.of(entry));
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));

        StringWriter stringWriter = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(stringWriter));

        controller.export("csv", null, null, null, null, null, response);

        verify(response).setContentType("text/csv");
        String csv = stringWriter.toString();
        assertTrue(csv.startsWith("dateTime,level,event,module,user,status,comment"));
        assertTrue(csv.contains("2024-01-15T10:30:00"));
        assertTrue(csv.contains("Ошибка"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void export_shouldReturn503_onStorageUnavailableException() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        doThrow(new StorageUnavailableException("Unavailable"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(), any(Consumer.class));

        assertThrows(ResponseStatusException.class,
                () -> controller.export("json", null, null, null, null, null, response));
    }

    @Test
    void csvValue_shouldReturnEmptyString_forNull() {
        assertEquals("", EventLogController.csvValue(null));
    }

    @Test
    void csvValue_shouldEscapeFormulaInjection() {
        String result = EventLogController.csvValue("=SUM(A1:A10)");
        assertEquals("\"'=SUM(A1:A10)\"", result);
    }

    @Test
    void csvValue_shouldQuoteCommas() {
        String result = EventLogController.csvValue("one,two");
        assertEquals("\"one,two\"", result);
    }

    @Test
    void csvValue_shouldReturnPlainValue_whenSafe() {
        assertEquals("simple", EventLogController.csvValue("simple"));
    }
}
