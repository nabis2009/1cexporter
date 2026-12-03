package com.onec.log.server.service;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EventLogSearchServiceTest {

    @Mock
    private EventLogQueryService queryService;

    private EventLogSearchService searchService;
    private OnecLogProperties properties;

    @BeforeEach
    void setUp() {
        properties = new OnecLogProperties();
        searchService = new EventLogSearchService(Optional.of(queryService), properties);
    }

    @Test
    void search_shouldReturnPageDto_whenQueryServicePresent() {
        var item = createTestItem();
        var result = new EventLogSearchResult(List.of(item), 1, 0, 50);
        when(queryService.searchEvents(any())).thenReturn(CompletableFuture.completedFuture(result));

        EventLogPageDto page = searchService.search(0, 50, null, null, null, null, null);

        assertEquals(1, page.getTotalItems());
        assertEquals(0, page.getPage());
        assertEquals(50, page.getPageSize());
        assertEquals(1, page.getTotalPages());
        assertEquals(1, page.getItems().size());

        EventLogEntryDto entry = page.getItems().getFirst();
        assertEquals("2024-01-15T10:30", entry.getDateTime());
        assertEquals("Ошибка", entry.getLevel());
        assertEquals("_$Data$_.Post", entry.getEvent());
        assertEquals("Document.SalesOrder", entry.getModule());
        assertEquals("Admin", entry.getUser());
        assertEquals("Зафиксирована", entry.getStatus());
        assertEquals("Test comment", entry.getComment());
    }

    @Test
    void search_shouldReturnEmptyPage_whenQueryServiceAbsent() {
        var serviceWithoutQuery = new EventLogSearchService(Optional.empty(), properties);

        EventLogPageDto page = serviceWithoutQuery.search(2, 25, "Error", null, null, null, null);

        assertEquals(0, page.getTotalItems());
        assertEquals(2, page.getPage());
        assertEquals(25, page.getPageSize());
        assertEquals(0, page.getTotalPages());
        assertTrue(page.getItems().isEmpty());
    }

    @Test
    void exportBatched_shouldInvokeConsumer_whenQueryServicePresent() {
        var item = createTestItem();
        var result = new EventLogSearchResult(List.of(item), 1, 0, 1000);
        when(queryService.searchEvents(any())).thenReturn(CompletableFuture.completedFuture(result));

        List<EventLogEntryDto> collected = new ArrayList<>();
        searchService.exportBatched("Error", null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertEquals(1, collected.size());
        assertEquals("Ошибка", collected.getFirst().getLevel());
    }

    @Test
    void exportBatched_shouldIterateMultipleBatches() {
        var item1 = createTestItem();
        var item2 = createTestItem();
        var page1 = new EventLogSearchResult(List.of(item1), 2, 0, 1000);
        var page2 = new EventLogSearchResult(List.of(item2), 2, 1, 1000);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(page1))
                .thenReturn(CompletableFuture.completedFuture(page2));

        List<EventLogEntryDto> collected = new ArrayList<>();
        searchService.exportBatched(null, null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertEquals(2, collected.size());
        verify(queryService, times(2)).searchEvents(any());
    }

    @Test
    void exportBatched_shouldNotInvokeConsumer_whenQueryServiceAbsent() {
        var serviceWithoutQuery = new EventLogSearchService(Optional.empty(), properties);

        List<EventLogEntryDto> collected = new ArrayList<>();
        serviceWithoutQuery.exportBatched(null, null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertTrue(collected.isEmpty());
    }

    @Test
    void exportBatched_shouldEnforceMaxExportRecords() {
        properties.getQuery().setMaxExportRecords(2);
        var limitedService = new EventLogSearchService(Optional.of(queryService), properties);

        var item = createTestItem();
        var page1 = new EventLogSearchResult(List.of(item, item), 5, 0, 1000);
        var page2 = new EventLogSearchResult(List.of(item, item), 5, 2, 1000);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(page1))
                .thenReturn(CompletableFuture.completedFuture(page2));

        List<EventLogEntryDto> collected = new ArrayList<>();
        limitedService.exportBatched(null, null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertEquals(2, collected.size());
        verify(queryService, times(1)).searchEvents(any());
    }

    @Test
    void exportBatched_shouldBeUnlimited_whenMaxExportRecordsIsZero() {
        properties.getQuery().setMaxExportRecords(0);
        var unlimitedService = new EventLogSearchService(Optional.of(queryService), properties);

        var item = createTestItem();
        var page1 = new EventLogSearchResult(List.of(item, item), 4, 0, 1000);
        var page2 = new EventLogSearchResult(List.of(item, item), 4, 2, 1000);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(page1))
                .thenReturn(CompletableFuture.completedFuture(page2));

        List<EventLogEntryDto> collected = new ArrayList<>();
        unlimitedService.exportBatched(null, null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertEquals(4, collected.size());
        verify(queryService, times(2)).searchEvents(any());
    }

    @Test
    void exportBatched_shouldStopAtExactLimit() {
        properties.getQuery().setMaxExportRecords(3);
        var limitedService = new EventLogSearchService(Optional.of(queryService), properties);

        var item = createTestItem();
        var page1 = new EventLogSearchResult(List.of(item, item), 5, 0, 1000);
        var page2 = new EventLogSearchResult(List.of(item, item), 5, 2, 1000);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(page1))
                .thenReturn(CompletableFuture.completedFuture(page2));

        List<EventLogEntryDto> collected = new ArrayList<>();
        limitedService.exportBatched(null, null, null, null, null, CancellationToken.NONE, collected::addAll);

        assertEquals(4, collected.size());
        verify(queryService, times(2)).searchEvents(any());

        ArgumentCaptor<EventLogSearchCriteria> captor = ArgumentCaptor.forClass(EventLogSearchCriteria.class);
        verify(queryService, times(2)).searchEvents(captor.capture());
        assertEquals(1, captor.getAllValues().get(1).limit());
    }

    @Test
    void search_shouldPassCorrectCriteria_withAllFilters() {
        var result = new EventLogSearchResult(List.of(), 0, 0, 50);
        when(queryService.searchEvents(any())).thenReturn(CompletableFuture.completedFuture(result));

        searchService.search(1, 25, "Error", "Document.SalesOrder",
                "_$Data$_.Post", "2024-01-01T00:00:00", "2024-12-31T23:59:59");

        ArgumentCaptor<EventLogSearchCriteria> captor = ArgumentCaptor.forClass(EventLogSearchCriteria.class);
        verify(queryService).searchEvents(captor.capture());

        EventLogSearchCriteria criteria = captor.getValue();
        assertEquals(25, criteria.offset());
        assertEquals(25, criteria.limit());
        assertEquals(Severity.ERROR, criteria.severity());
        assertEquals("Document.SalesOrder", criteria.metadata());
        assertEquals("_$Data$_.Post", criteria.event());
        assertEquals(LocalDateTime.of(2024, 1, 1, 0, 0, 0), criteria.dateTimeFrom());
        assertEquals(LocalDateTime.of(2024, 12, 31, 23, 59, 59), criteria.dateTimeTo());
        assertEquals(SortField.DATE_TIME, criteria.sortField());
        assertFalse(criteria.sortAscending());
    }

    @Test
    void buildCriteria_shouldParseValidIsoDates() {
        EventLogSearchCriteria criteria = searchService.buildCriteria(
                null, null, null,
                "2024-06-15T14:30:00", "2024-06-15T18:45:30",
                0, 50);

        assertEquals(LocalDateTime.of(2024, 6, 15, 14, 30, 0), criteria.dateTimeFrom());
        assertEquals(LocalDateTime.of(2024, 6, 15, 18, 45, 30), criteria.dateTimeTo());
    }

    @Test
    void buildCriteria_shouldThrowDateTimeParseException_forInvalidFromDate() {
        DateTimeParseException exception = assertThrows(DateTimeParseException.class,
                () -> searchService.buildCriteria(
                        null, null, null,
                        "not-a-date", null,
                        0, 50));

        assertTrue(exception.getMessage().contains("from"));
        assertTrue(exception.getMessage().contains("not-a-date"));
    }

    @Test
    void buildCriteria_shouldThrowDateTimeParseException_forInvalidToDate() {
        DateTimeParseException exception = assertThrows(DateTimeParseException.class,
                () -> searchService.buildCriteria(
                        null, null, null,
                        null, "invalid",
                        0, 50));

        assertTrue(exception.getMessage().contains("to"));
        assertTrue(exception.getMessage().contains("invalid"));
    }

    @Test
    void search_shouldThrowStorageUnavailableException_onCompletionException() {
        var cause = new StorageUnavailableException("Circuit breaker is open");
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.failedFuture(cause));

        assertThrows(StorageUnavailableException.class,
                () -> searchService.search(0, 50, null, null, null, null, null));
    }

    @Test
    void search_shouldThrowStorageTimeoutException_onTimeoutException() {
        var cause = new TimeoutException("Query timed out after 30s");
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.failedFuture(cause));

        StorageTimeoutException thrown = assertThrows(StorageTimeoutException.class,
                () -> searchService.search(0, 50, null, null, null, null, null));

        assertEquals("Storage query timed out", thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    @Test
    void exportBatched_shouldThrowStorageTimeoutException_onTimeoutException() {
        var cause = new TimeoutException("Query timed out after 30s");
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.failedFuture(cause));

        StorageTimeoutException thrown = assertThrows(StorageTimeoutException.class,
                () -> searchService.exportBatched(null, null, null, null, null, CancellationToken.NONE, batch -> {}));

        assertEquals("Storage query timed out", thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    /**
     * Отмена на границе пакета. Второго запроса к хранилищу быть не должно, а вызывающий обязан
     * узнать о прекращении: без этого он допишет закрывающую скобку и оборванная выгрузка станет
     * неотличима от полной — ровно та ошибка, ради которой отмена и заводится.
     */
    @Test
    void exportBatched_shouldStopFetching_whenCancelledBetweenBatches() {
        var page1 = new EventLogSearchResult(List.of(createTestItem()), 5, 0, 1000);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(page1));

        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<EventLogEntryDto> collected = new ArrayList<>();

        assertThrows(ExportCancelledException.class,
                () -> searchService.exportBatched(null, null, null, null, null, cancelled::get,
                        batch -> {
                            collected.addAll(batch);
                            cancelled.set(true);
                        }));

        assertEquals(1, collected.size(), "уже отданный пакет обязан дойти до клиента целиком");
        verify(queryService, times(1)).searchEvents(any());
    }

    /** Остановка застала выгрузку до первого запроса — к хранилищу не идём вовсе. */
    @Test
    void exportBatched_shouldNotQueryStorage_whenCancelledBeforeStart() {
        List<EventLogEntryDto> collected = new ArrayList<>();

        assertThrows(ExportCancelledException.class,
                () -> searchService.exportBatched(null, null, null, null, null, () -> true,
                        collected::addAll));

        assertTrue(collected.isEmpty());
        verify(queryService, never()).searchEvents(any());
    }

    @Test
    void search_shouldThrowStorageException_onCompletionException() {
        var cause = new StorageException("Connection refused");
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.failedFuture(cause));

        assertThrows(StorageException.class,
                () -> searchService.search(0, 50, null, null, null, null, null));
    }

    @Test
    void search_shouldRethrowCompletionException_forUnknownCause() {
        var cause = new RuntimeException("Unexpected");
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.failedFuture(cause));

        assertThrows(CompletionException.class,
                () -> searchService.search(0, 50, null, null, null, null, null));
    }

    @Test
    void search_shouldCalculateTotalPages_correctly() {
        var result = new EventLogSearchResult(List.of(), 101, 0, 50);
        when(queryService.searchEvents(any())).thenReturn(CompletableFuture.completedFuture(result));

        EventLogPageDto page = searchService.search(0, 50, null, null, null, null, null);

        assertEquals(3, page.getTotalPages());
    }

    @Test
    void search_shouldCalculateOffset_fromPageAndSize() {
        var result = new EventLogSearchResult(List.of(), 0, 75, 25);
        when(queryService.searchEvents(any())).thenReturn(CompletableFuture.completedFuture(result));

        searchService.search(3, 25, null, null, null, null, null);

        ArgumentCaptor<EventLogSearchCriteria> captor = ArgumentCaptor.forClass(EventLogSearchCriteria.class);
        verify(queryService).searchEvents(captor.capture());
        assertEquals(75, captor.getValue().offset());
        assertEquals(25, captor.getValue().limit());
    }

    @Test
    void toEntryDto_shouldMapRequiredFields() {
        var item = new EventLogItem(
                "test.lgp", 0, 0, 1,
                LocalDateTime.of(2024, 1, 1, 0, 0),
                TransactionStatus.NONE,
                null, 0,
                null, null, null, null,
                0, null, Severity.INFORMATION, null,
                null, null, null, null,
                null, 0, 0, 0);

        EventLogEntryDto dto = searchService.toEntryDto(item);

        assertEquals("2024-01-01T00:00", dto.getDateTime());
        assertEquals("Информация", dto.getLevel());
        assertEquals("Нет транзакции", dto.getStatus());
    }

    @Test
    void toEntryDto_shouldReturnNullForAbsentOptionalFields() {
        var item = new EventLogItem(
                "test.lgp", 0, 0, 1,
                LocalDateTime.of(2024, 1, 1, 0, 0),
                TransactionStatus.NONE,
                null, 0,
                null, null, null, null,
                0, null, Severity.INFORMATION, null,
                null, null, null, null,
                null, 0, 0, 0);

        EventLogEntryDto dto = searchService.toEntryDto(item);

        assertNull(dto.getEvent());
        assertNull(dto.getModule());
        assertNull(dto.getUser());
        assertNull(dto.getComment());
    }

    @Test
    void buildCriteria_shouldThrowIllegalArgumentException_forInvalidSeverity() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> searchService.buildCriteria(
                        "CriticalError", null, null,
                        null, null,
                        0, 50));

        assertTrue(exception.getMessage().contains("CriticalError"));
        assertTrue(exception.getMessage().contains("Valid values"));
    }

    @Test
    void buildCriteria_shouldThrowIllegalArgumentException_whenFromAfterTo() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> searchService.buildCriteria(
                        null, null, null,
                        "2024-12-31T23:59:59", "2024-01-01T00:00:00",
                        0, 50));

        assertTrue(exception.getMessage().contains("dateTimeFrom must not be after dateTimeTo"));
    }

    @Test
    void buildCriteria_shouldIgnoreBlankFilters() {
        EventLogSearchCriteria criteria = searchService.buildCriteria(
                "  ", "  ", "  ", "  ", "  ",
                0, 50);

        assertNull(criteria.severity());
        assertNull(criteria.metadata());
        assertNull(criteria.event());
        assertNull(criteria.dateTimeFrom());
        assertNull(criteria.dateTimeTo());
    }

    @Test
    void search_pageTimesSizeOverflowingInt_isRejectedBeforeReachingStorage() {
        // page * size в int-арифметике переполнялся и давал отрицательный offset: 400 получался
        // случайно, из проверки внутри критериев, а не по замыслу.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> searchService.search(2_147_484, 1000, null, null, null, null, null));

        assertTrue(e.getMessage().contains("2147484000"), "в сообщении должно быть само смещение: " + e.getMessage());
        verify(queryService, never()).searchEvents(any());
    }

    @Test
    void search_offsetAboveLimit_isRejected() {
        properties.getQuery().setMaxSearchOffset(1000);
        searchService = new EventLogSearchService(Optional.of(queryService), properties);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> searchService.search(11, 100, null, null, null, null, null));

        assertTrue(e.getMessage().contains("1000"), e.getMessage());
        verify(queryService, never()).searchEvents(any());
    }

    @Test
    void search_offsetExactlyAtLimit_isAllowed() {
        properties.getQuery().setMaxSearchOffset(1000);
        searchService = new EventLogSearchService(Optional.of(queryService), properties);
        when(queryService.searchEvents(any()))
                .thenReturn(CompletableFuture.completedFuture(new EventLogSearchResult(List.of(), 0, 1000, 100)));

        searchService.search(10, 100, null, null, null, null, null);

        ArgumentCaptor<EventLogSearchCriteria> captor = ArgumentCaptor.forClass(EventLogSearchCriteria.class);
        verify(queryService).searchEvents(captor.capture());
        assertEquals(1000, captor.getValue().offset(), "граничное значение обязано проходить");
    }

    @Test
    void search_maxedOutLimit_stillRejectsOffsetsBeyondIntRange() {
        // Верхняя граница самого свойства: даже при maxSearchOffset = Integer.MAX_VALUE смещение,
        // не влезающее в int, до хранилища не доходит — то есть сужение (int) computed ниже по коду
        // не может получить переполненное значение ни при какой допустимой конфигурации.
        properties.getQuery().setMaxSearchOffset(Integer.MAX_VALUE);
        searchService = new EventLogSearchService(Optional.of(queryService), properties);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> searchService.search(3_000_000, 1000, null, null, null, null, null));

        assertTrue(e.getMessage().contains("3000000000"), e.getMessage());
        verify(queryService, never()).searchEvents(any());
    }

    private static EventLogItem createTestItem() {
        return new EventLogItem(
                "test.lgp", 100, 50, 1,
                LocalDateTime.of(2024, 1, 15, 10, 30, 0),
                TransactionStatus.COMMITTED,
                LocalDateTime.of(2024, 1, 15, 10, 29, 0),
                42,
                "user-uuid-123",
                "Admin",
                "SERVER-01",
                "BackgroundJob",
                1001,
                "_$Data$_.Post",
                Severity.ERROR,
                "Test comment",
                "meta-uuid-456",
                "Document.SalesOrder",
                "Some data",
                "Data presentation",
                "app-server",
                1541, 1560, 99);
    }
}
