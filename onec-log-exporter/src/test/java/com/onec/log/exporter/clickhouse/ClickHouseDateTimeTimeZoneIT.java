package com.onec.log.exporter.clickhouse;

import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.exporter.circuitbreaker.CircuitBreaker;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.testkit.AbstractClickHouseE2ETest;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Пинует контракт {@code EventLogItem.dateTime}: время события — это «стенные часы» информационной
 * базы, которые должны лечь в {@code DateTime64(6, 'UTC')} и вернуться обратно посимвольно,
 * независимо от таймзоны JVM. Реализация контракта — {@link ClickHouseDateTimes}, история — #71.
 *
 * <p>Тест подменяет дефолтную таймзону JVM на {@code Asia/Kolkata} (+05:30, без перехода на летнее
 * время), потому что без подмены он ничего не проверяет. Существующий
 * {@link ClickHouseEventLogQueryServiceIT} тот же дефект ловит — но только на машине, чья таймзона
 * отличается от UTC; в контейнерах CI, где таймзона UTC, сдвиг равен нулю и тест зелёный при
 * сломанной записи. Замерено: с откаченной правкой на {@code clickhouse-jdbc 0.10.0} этот класс
 * краснеет в общем прогоне модуля — в том числе после того, как драйвер уже отработал в соседнем
 * IT того же форка, то есть таймзону он читает на каждый вызов, а не кэширует при загрузке.
 *
 * <p>Проверок две, и обе нужны: сырое серверное значение ловит сдвиг «на проводе», а round-trip
 * через {@link ClickHouseEventLogQueryService} — рассогласование между записью и параметрами
 * фильтра. Один только round-trip прошёл бы и при симметричном сдвиге записи и чтения, когда в
 * базе лежит неправильное время, а выборка при этом возвращает правильные строки.
 */
class ClickHouseDateTimeTimeZoneIT extends AbstractClickHouseE2ETest {

    /** Смещение с получасом — половинчатый сдвиг не спрячется за округлением до часа. */
    private static final TimeZone NON_UTC_ZONE = TimeZone.getTimeZone("Asia/Kolkata");

    private static final String DATABASE = "tz_contract";

    private static final LocalDateTime EVENT_TIME = LocalDateTime.of(2024, 1, 15, 10, 0, 0);
    private static final LocalDateTime TRANSACTION_TIME = LocalDateTime.of(2024, 1, 15, 9, 30, 0);

    /** Формат, в котором ClickHouse отдаёт {@code toString(DateTime64(6, …))}. */
    private static final DateTimeFormatter SERVER_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");

    private static TimeZone originalTimeZone;
    private static String connectionUrl;
    private static ClickHouseStorage storage;
    private static ClickHouseEventLogQueryService queryService;
    private static ExecutorService executorService;

    @BeforeAll
    static void setUp() {
        originalTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(NON_UTC_ZONE);

        connectionUrl = getClickHouseJdbcUrlWithoutDatabase() + "/" + DATABASE
                + "?user=" + CLICKHOUSE_TEST_USERNAME + "&password=" + CLICKHOUSE_TEST_PASSWORD;
        executorService = Executors.newVirtualThreadPerTaskExecutor();

        storage = ClickHouseStorage.builder(connectionUrl)
                .maxConcurrentWrites(2)
                .executorService(executorService)
                .build();

        EventLogItem item = TestDataGenerator.builder()
                .id(1L).fileName("tz.lgp").endPosition(100L).lgfEndPosition(200L)
                .dateTime(EVENT_TIME)
                .transactionDateTime(TRANSACTION_TIME)
                .severity(Severity.INFORMATION)
                .transactionStatus(TransactionStatus.COMMITTED)
                .user("Admin").computer("SERVER01").application("1CV8")
                .event("_$Data$_.Update").metadata("Catalog.Products")
                .session(1001L)
                .build();

        storage.writeEventLogDataAsync(List.of(item)).join();

        ClickHouseClient queryClient = new ClickHouseClient(connectionUrl);
        CircuitBreaker circuitBreaker = CircuitBreaker.builder("tz-contract-query")
                .failureThreshold(5)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedCallsInHalfOpen(2)
                .build();

        queryService = new ClickHouseEventLogQueryService(queryClient, circuitBreaker, executorService, null);
    }

    @AfterAll
    static void tearDown() throws Exception {
        try {
            if (queryService != null) {
                queryService.close();
            }
            if (storage != null) {
                storage.close();
            }
            if (executorService != null) {
                executorService.close();
            }
        } finally {
            if (originalTimeZone != null) {
                TimeZone.setDefault(originalTimeZone);
            }
        }
    }

    @Test
    void write_underNonUtcJvmZone_shouldStoreWallClockTimeVerbatim() throws Exception {
        try (Connection conn = DriverManager.getConnection(connectionUrl);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT toString(DateTime) AS dt, toString(TransactionDate) AS td"
                             + " FROM " + DATABASE + ".EventLogItems")) {

            assertTrue(rs.next(), "written row must be readable");
            assertEquals(EVENT_TIME.format(SERVER_FORMAT), rs.getString("dt"),
                    "DateTime must be stored as the 1C wall clock, not shifted by the JVM offset");
            assertEquals(TRANSACTION_TIME.format(SERVER_FORMAT), rs.getString("td"),
                    "TransactionDate must be stored as the 1C wall clock, not shifted by the JVM offset");
        }
    }

    @Test
    void searchEvents_underNonUtcJvmZone_shouldMatchAndReturnWallClockTime() {
        EventLogSearchCriteria criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(EVENT_TIME)
                .dateTimeTo(EVENT_TIME)
                .limit(10)
                .build();

        EventLogSearchResult result = queryService.searchEvents(criteria).join();

        assertEquals(1, result.totalCount(),
                "range bounds must be bound in the same zone the value was written in");
        assertEquals(EVENT_TIME, result.items().getFirst().getDateTime(),
                "read value must be the 1C wall clock, not shifted by the JVM offset");
    }
}
