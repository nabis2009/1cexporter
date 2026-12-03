package com.onec.log.exporter.clickhouse;

import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.onec.log.exporter.circuitbreaker.CircuitBreakerTestSupport.tripOpen;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ClickHouseEventLogQueryServiceTest {

    private ClickHouseClient client;
    private CircuitBreaker circuitBreaker;
    private ExecutorService executorService;
    private ClickHouseEventLogQueryService queryService;

    @BeforeEach
    void setUp() {
        client = Mockito.mock(ClickHouseClient.class);
        lenient().when(client.getDatabaseName()).thenReturn("test_db");

        circuitBreaker = CircuitBreaker.builder("test-query")
                .failureThreshold(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();
        executorService = Executors.newVirtualThreadPerTaskExecutor();

        queryService = new ClickHouseEventLogQueryService(client, circuitBreaker, executorService, null);
    }

    @AfterEach
    void tearDown() {
        executorService.close();
    }

    private void mockCountAndSearchResults(long totalCount, ResultSet searchRs) throws SQLException {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(totalCount);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);
    }

    @Test
    void searchEvents_withFullCriteria_shouldBuildCorrectSql() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.ERROR)
                .transactionStatus(TransactionStatus.COMMITTED)
                .user("admin")
                .computer("SERVER01")
                .application("1CV8")
                .event("_$Data$_.Update")
                .metadata("Catalog.Products")
                .session(12345L)
                .comment("important")
                .data("test data")
                .dateTimeFrom(LocalDateTime.of(2024, 1, 1, 0, 0))
                .dateTimeTo(LocalDateTime.of(2024, 12, 31, 23, 59))
                .offset(0)
                .limit(50)
                .sortField(SortField.DATE_TIME)
                .sortAscending(false)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertTrue(result.items().isEmpty());
        assertEquals(0, result.totalCount());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        String countSql = sqlCaptor.getAllValues().get(0);
        assertTrue(countSql.contains("COUNT(*)"), "Count SQL should contain COUNT(*)");
        assertTrue(countSql.contains("WHERE"), "Count SQL should have WHERE clause");

        String searchSql = sqlCaptor.getAllValues().get(1);
        assertTrue(searchSql.contains("SELECT"), "Search SQL should contain SELECT");
        assertTrue(searchSql.contains("WHERE"), "Search SQL should have WHERE clause");
        assertTrue(searchSql.contains("LIMIT"), "Search SQL should have LIMIT");
    }

    @Test
    void searchEvents_withEmptyCriteria_shouldSelectWithoutWhere() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertTrue(result.items().isEmpty());

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        String countSql = sqlCaptor.getAllValues().get(0);
        assertFalse(countSql.contains("WHERE"), "Count SQL without filters should not have WHERE");

        String searchSql = sqlCaptor.getAllValues().get(1);
        assertFalse(searchSql.contains("WHERE"), "Search SQL without filters should not have WHERE");
    }

    @Test
    void countEvents_shouldReturnCorrectCount() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(42L);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        Long count = queryService.countEvents(criteria).join();

        assertEquals(42L, count);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();

        assertTrue(sql.contains("COUNT(*)"));
        assertFalse(sql.contains("LIMIT"));
        assertFalse(sql.contains("OFFSET"));
        assertFalse(sql.contains("ORDER BY"));
    }

    @Test
    void searchEvents_whenCircuitBreakerOpen_shouldThrowStorageUnavailableException() {
        tripOpen(circuitBreaker);
        assertEquals(CircuitBreaker.State.OPEN, circuitBreaker.getState());

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.searchEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(StorageUnavailableException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("temporarily unavailable"));
    }

    @Test
    void searchEvents_whenSqlException_shouldThrowStorageException() throws Exception {
        when(client.getConnection()).thenThrow(new SQLException("Connection refused"));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.searchEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(StorageException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("test_db"));
    }

    @ParameterizedTest
    @EnumSource(SortField.class)
    void searchEvents_shouldMapAllSortFields(SortField sortField) throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .sortField(sortField)
                .sortAscending(true)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();
        assertNotNull(result);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        String searchSql = sqlCaptor.getAllValues().get(1);

        String expectedColumn = switch (sortField) {
            case DATE_TIME -> "DateTime";
            case SEVERITY -> "Severity";
            case USER -> "\"User\"";
            case COMPUTER -> "Computer";
            case APPLICATION -> "Application";
            case EVENT -> "Event";
            case SESSION -> "Session";
            case METADATA -> "Metadata";
            case CONNECTION -> "\"Connection\"";
            case SERVER -> "Server";
        };

        assertTrue(searchSql.contains("ORDER BY " + expectedColumn + " ASC"),
                "Should contain ORDER BY " + expectedColumn + " ASC for " + sortField + " in SQL: " + searchSql);
    }

    @Test
    void searchEvents_withCommentFilter_shouldUseLike() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("search term")
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        assertTrue(sqlCaptor.getAllValues().get(0).contains("Comment LIKE ?"));
        assertTrue(sqlCaptor.getAllValues().get(1).contains("Comment LIKE ?"));

        verify(countPs).setString(1, "%search term%");
        verify(searchPs).setString(1, "%search term%");
    }

    @Test
    void searchEvents_withDataFilter_shouldUseLike() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .data("xml content")
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        assertTrue(sqlCaptor.getAllValues().get(0).contains("Data LIKE ?"));
        assertTrue(sqlCaptor.getAllValues().get(1).contains("Data LIKE ?"));
    }

    @Test
    void searchEvents_shouldApplyPagination() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .offset(100)
                .limit(25)
                .build();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        String searchSql = sqlCaptor.getAllValues().get(1);
        assertTrue(searchSql.contains("LIMIT ?"), "Should contain LIMIT ?");
        assertTrue(searchSql.contains("OFFSET ?"), "Should contain OFFSET ?");

        verify(searchPs).setInt(anyInt(), eq(25));
        verify(searchPs).setInt(anyInt(), eq(100));
    }

    @Test
    void searchEvents_withEmptyResultSet_shouldReturnEmptyResult() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertNotNull(result);
        assertTrue(result.items().isEmpty());
        assertEquals(0, result.totalCount());
        assertEquals(0, result.offset());
        assertEquals(EventLogSearchCriteria.DEFAULT_LIMIT, result.limit());
    }

    @Test
    void searchEvents_withResults_shouldMapRowsCorrectly() throws Exception {
        ResultSet searchRs = mock(ResultSet.class);
        when(searchRs.next()).thenReturn(true, false);
        when(searchRs.getString("FileName")).thenReturn("test.lgp");
        when(searchRs.getLong("EndPosition")).thenReturn(100L);
        when(searchRs.getLong("LgfEndPosition")).thenReturn(200L);
        when(searchRs.getLong("Id")).thenReturn(1L);
        when(searchRs.getObject("DateTime", OffsetDateTime.class))
                .thenReturn(LocalDateTime.of(2024, 1, 15, 10, 30).atOffset(ZoneOffset.UTC));
        when(searchRs.getString("TransactionStatus")).thenReturn("Зафиксирована");
        when(searchRs.getObject("TransactionDate", OffsetDateTime.class)).thenReturn(null);
        when(searchRs.getLong("TransactionNumber")).thenReturn(0L);
        when(searchRs.getString("UserUuid")).thenReturn("uuid-1");
        when(searchRs.getString("User")).thenReturn("Admin");
        when(searchRs.getString("Computer")).thenReturn("SERVER01");
        when(searchRs.getString("Application")).thenReturn("1CV8");
        when(searchRs.getLong("Connection")).thenReturn(5L);
        when(searchRs.getString("Event")).thenReturn("_$Data$_.Update");
        when(searchRs.getString("Severity")).thenReturn("Ошибка");
        when(searchRs.getString("Comment")).thenReturn("test comment");
        when(searchRs.getString("MetadataUuid")).thenReturn("meta-uuid");
        when(searchRs.getString("Metadata")).thenReturn("Catalog.Products");
        when(searchRs.getString("Data")).thenReturn("<data/>");
        when(searchRs.getString("DataPresentation")).thenReturn("presentation");
        when(searchRs.getString("Server")).thenReturn("srv");
        when(searchRs.getInt("MainPort")).thenReturn(1541);
        when(searchRs.getInt("AddPort")).thenReturn(1560);
        when(searchRs.getLong("Session")).thenReturn(999L);

        mockCountAndSearchResults(1L, searchRs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(1, result.items().size());
        assertEquals(1, result.totalCount());

        var item = result.items().getFirst();
        assertEquals("test.lgp", item.getFileName());
        assertEquals(100L, item.getEndPosition());
        assertEquals(1L, item.getId());
        assertEquals("Admin", item.getUser());
        assertEquals(Severity.ERROR, item.getSeverity());
        assertEquals(TransactionStatus.COMMITTED, item.getTransactionStatus());
        assertEquals("Catalog.Products", item.getMetadata());
        assertEquals(999L, item.getSession());
        assertEquals(LocalDateTime.of(2024, 1, 15, 10, 30), item.getDateTime());
        assertNull(item.getTransactionDateTime());
    }

    @Test
    void countEvents_whenSqlException_shouldThrowStorageException() throws Exception {
        when(client.getConnection()).thenThrow(new SQLException("Timeout"));

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        var future = queryService.countEvents(criteria);
        CompletionException ex = assertThrows(CompletionException.class, future::join);

        assertInstanceOf(StorageException.class, ex.getCause());
    }

    @Test
    void searchEvents_withNullCriteria_shouldThrowNpe() {
        assertThrows(NullPointerException.class, () -> queryService.searchEvents(null));
    }

    @Test
    void countEvents_withNullCriteria_shouldThrowNpe() {
        assertThrows(NullPointerException.class, () -> queryService.countEvents(null));
    }

    @Test
    void constructor_withNullClient_shouldThrowNpe() {
        assertThrows(NullPointerException.class,
                () -> new ClickHouseEventLogQueryService(null, circuitBreaker, executorService, null));
    }

    @Test
    void constructor_withNullCircuitBreaker_shouldThrowNpe() {
        assertThrows(NullPointerException.class,
                () -> new ClickHouseEventLogQueryService(client, null, executorService, null));
    }

    @Test
    void constructor_withNullExecutorService_shouldCreateOwnExecutor() {
        var qs = new ClickHouseEventLogQueryService(client, circuitBreaker, null, null);
        assertNotNull(qs);
        qs.close();
    }

    @Test
    void searchEvents_withSeverityFilter_shouldPassEnumValue() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .severity(Severity.WARNING)
                .build();

        queryService.searchEvents(criteria).join();

        verify(countPs).setString(1, "Предупреждение");
        verify(searchPs).setString(1, "Предупреждение");
    }

    @Test
    void searchEvents_withTransactionStatusFilter_shouldPassEnumValue() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .transactionStatus(TransactionStatus.ROLLED_BACK)
                .build();

        queryService.searchEvents(criteria).join();

        verify(countPs).setString(1, "Отменена");
        verify(searchPs).setString(1, "Отменена");
    }

    @Test
    void searchEvents_defaultSortOrder_shouldOrderByDateTimeDesc() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.defaults();

        queryService.searchEvents(criteria).join();

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCaptor.capture());

        String searchSql = sqlCaptor.getAllValues().get(1);
        assertTrue(searchSql.contains("ORDER BY DateTime DESC"), "Default sort should be DateTime DESC");
    }

    @Test
    void searchEvents_withCommentContainingSpecialChars_shouldEscapeLikePattern() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .comment("100%_done\\test")
                .build();

        queryService.searchEvents(criteria).join();

        verify(countPs).setString(1, "%100\\%\\_done\\\\test%");
        verify(searchPs).setString(1, "%100\\%\\_done\\\\test%");
    }

    @Test
    void searchEvents_withDateTimeFilter_shouldBindBoundsAtExplicitUtc() throws Exception {
        Connection conn = mock(Connection.class);
        when(client.getConnection()).thenReturn(conn);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true);
        when(countRs.getLong(1)).thenReturn(0L);

        PreparedStatement searchPs = mock(PreparedStatement.class);
        ResultSet searchRs = mock(ResultSet.class);
        when(searchPs.executeQuery()).thenReturn(searchRs);
        when(searchRs.next()).thenReturn(false);

        when(conn.prepareStatement(anyString())).thenReturn(countPs, searchPs);

        LocalDateTime from = LocalDateTime.of(2024, 6, 1, 0, 0);
        LocalDateTime to = LocalDateTime.of(2024, 6, 30, 23, 59);

        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(from)
                .dateTimeTo(to)
                .build();

        queryService.searchEvents(criteria).join();

        // Явный UTC, а не голый LocalDateTime: драйвер 0.9.7+ трактует время без зоны как локальное
        // для JVM и сдвигает границы диапазона на её offset — см. ClickHouseDateTimes и issue #71.
        verify(countPs).setObject(1, from.atOffset(ZoneOffset.UTC));
        verify(countPs).setObject(2, to.atOffset(ZoneOffset.UTC));
        verify(searchPs).setObject(1, from.atOffset(ZoneOffset.UTC));
        verify(searchPs).setObject(2, to.atOffset(ZoneOffset.UTC));

        verify(countPs, never()).setTimestamp(anyInt(), any(Timestamp.class));
        verify(searchPs, never()).setTimestamp(anyInt(), any(Timestamp.class));
    }

    @Test
    void close_shouldCloseClient() {
        queryService.close();

        verify(client).close();
    }
}
