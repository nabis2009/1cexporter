package com.onec.log.server.controller;

import com.onec.log.core.CancellationToken;

import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.server.service.EventLogSearchService;
import com.onec.log.server.service.ExportConcurrencyLimiter;
import com.onec.log.starter.OnecLogProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.onec.log.server.service.ExportCancelledException;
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
import java.io.Writer;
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

    /** Флаг остановки под контролем теста: по умолчанию опущен, поднимается только там, где нужен. */
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    private EventLogController controller;

    @BeforeEach
    void setUp() {
        // Лимит по умолчанию: юнит-тесты идут по одной выгрузке за раз, отбить их нечем, и
        // подменять лимитер здесь нечего — проверяется поведение контроллера, а не лимита.
        controller = new EventLogController(objectMapper, searchService, shuttingDown::get,
                new ExportConcurrencyLimiter(new OnecLogProperties(), new SimpleMeterRegistry()));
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

    /**
     * Отказ ДО первого байта — статус ещё можно выставить, поведение прежнее.
     * Дополняет {@code export_shouldReturn504_onStorageTimeoutException}: там isCommitted()
     * не задан явно и совпадает с дефолтом мока, здесь условие проговорено.
     */
    @SuppressWarnings("unchecked")
    @Test
    void export_shouldMapToStatus_whenResponseNotYetCommitted() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        when(response.isCommitted()).thenReturn(false);
        doThrow(new StorageException("backend exploded"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("json", null, null, null, null, null, response));

        assertEquals(500, exception.getStatusCode().value());
    }

    /**
     * Отказ ПОСЛЕ коммита заголовков. ResponseStatusException здесь уже ничего не меняет —
     * статус и заголовки ушли клиенту, — и выгрузка приезжала усечённой с кодом 200, то есть
     * выглядела полной.
     *
     * <p>Вместо этого пробрасывается IOException: обработка прекращается, отказ попадает в лог, а
     * тело остаётся незавершённым — именно оно и служит клиенту сигналом. Оборвать соединение из
     * контроллера нельзя: контейнер обработает исключение штатно и ответ всё равно завершит
     * корректно (проверено на реальном порту в {@code EventLogExportAbortIntegrationTest}).
     */
    @SuppressWarnings("unchecked")
    @Test
    void export_shouldLeaveBodyIncomplete_whenResponseAlreadyCommitted() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        when(response.isCommitted()).thenReturn(true);
        doThrow(new StorageException("backend exploded mid-stream"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        IOException thrown = assertThrows(IOException.class,
                () -> controller.export("json", null, null, null, null, null, response));

        assertTrue(thrown.getMessage().contains("aborted"),
                "отказ должен быть явным, а не замаскированным под успешный ответ");
        assertInstanceOf(StorageException.class, thrown.getCause(),
                "исходная причина обязана сохраниться для диагностики");
    }

    /** Тот же путь для CSV — проверка стоит в общей точке и формат не различает. */
    @SuppressWarnings("unchecked")
    @Test
    void exportCsv_shouldLeaveBodyIncomplete_whenResponseAlreadyCommitted() throws IOException {
        when(response.getWriter()).thenReturn(new PrintWriter(Writer.nullWriter()));
        when(response.isCommitted()).thenReturn(true);
        doThrow(new StorageException("backend exploded mid-stream"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        assertThrows(IOException.class,
                () -> controller.export("csv", null, null, null, null, null, response));
    }

    @SuppressWarnings("unchecked")
    @Test
    void export_shouldReturn504_onStorageTimeoutException() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        doThrow(new StorageTimeoutException("Query timed out"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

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
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(6);
            consumer.accept(List.of(entry));
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));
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
            Consumer<List<EventLogEntryDto>> consumer = invocation.getArgument(6);
            consumer.accept(List.of(entry));
            return null;
        }).when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));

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
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        assertThrows(ResponseStatusException.class,
                () -> controller.export("json", null, null, null, null, null, response));
    }

    /**
     * Остановка застала выгрузку до коммита заголовков — единственный момент, когда клиенту ещё
     * можно сказать правду статусом, а не оборванным телом.
     */
    @SuppressWarnings("unchecked")
    @Test
    void export_shouldReturn503WithRetryAfter_whenCancelledBeforeCommit() throws IOException {
        when(response.getOutputStream()).thenReturn(outputStream);
        when(response.isCommitted()).thenReturn(false);
        doThrow(new ExportCancelledException("Export cancelled after 0 record(s)"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("json", null, null, null, null, null, response));

        assertEquals(503, exception.getStatusCode().value());
        verify(response).reset();
        verify(response).setHeader("Retry-After", "30");
    }

    /** После коммита статус уже ушёл — остаётся признак неполноты в теле, как и при отказе. */
    @SuppressWarnings("unchecked")
    @Test
    void exportCsv_shouldLeaveBodyIncomplete_whenCancelledAfterCommit() throws IOException {
        StringWriter body = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        when(response.isCommitted()).thenReturn(true);
        doThrow(new ExportCancelledException("Export cancelled after 1000 record(s)"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        assertThrows(IOException.class,
                () -> controller.export("csv", null, null, null, null, null, response));

        assertTrue(body.toString().contains("#ERROR: export aborted before completion"),
                "клиент обязан увидеть, что выгрузка неполная");
    }

    /**
     * Тот же размен для отказа хранилища, а не только для отмены. До условного сентинела CSV
     * отдавал здесь {@code 200} с {@code #ERROR}-строкой — {@code flush()} коммитил ответ раньше,
     * чем ветка статуса успевала сработать, — то есть расходился и с JSON, и с контрактом в
     * {@code docs/API.md} («Прерывание до первого байта отдаётся обычным статусом»).
     */
    @SuppressWarnings("unchecked")
    @Test
    void exportCsv_shouldReturnStatus_whenStorageFailsBeforeCommit() throws IOException {
        StringWriter body = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        when(response.isCommitted()).thenReturn(false);
        doThrow(new StorageException("backend exploded"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("csv", null, null, null, null, null, response));

        assertEquals(500, exception.getStatusCode().value());
        assertFalse(body.toString().contains("#ERROR"),
                "до коммита признак неполноты не нужен — статус говорит точнее");
        verify(response).reset();
    }

    /**
     * CSV не должен разменивать честный статус на сентинел: {@code flush()} при записи сентинела
     * коммитит ответ, и безусловная запись отняла бы у незакоммиченного CSV тот самый 503,
     * который JSON в этой же ситуации получает.
     */
    @SuppressWarnings("unchecked")
    @Test
    void exportCsv_shouldPreferStatusOverSentinel_whenNotYetCommitted() throws IOException {
        StringWriter body = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(body));
        when(response.isCommitted()).thenReturn(false);
        doThrow(new ExportCancelledException("Export cancelled after 0 record(s)"))
                .when(searchService).exportBatched(
                        isNull(), isNull(), isNull(), isNull(), isNull(),
                        any(CancellationToken.class), any(Consumer.class));

        ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                () -> controller.export("csv", null, null, null, null, null, response));

        assertEquals(503, exception.getStatusCode().value());
        assertFalse(body.toString().contains("#ERROR"),
                "сентинел закоммитил бы ответ и отнял возможность ответить статусом");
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
