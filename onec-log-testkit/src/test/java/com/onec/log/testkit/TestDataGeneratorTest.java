package com.onec.log.testkit;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("TestDataGenerator")
class TestDataGeneratorTest {

    @Nested
    @DisplayName("generateBatch")
    class GenerateBatchTest {

        @Test
        @DisplayName("should throw IllegalArgumentException for negative count")
        void shouldThrowForNegativeCount() {
            assertThrows(IllegalArgumentException.class, () ->
                    TestDataGenerator.generateBatch(-1));
        }

        @Test
        @DisplayName("should return empty list for zero count")
        void shouldReturnEmptyListForZeroCount() {
            List<EventLogItem> result = TestDataGenerator.generateBatch(0);
            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("should return correct number of items")
        void shouldReturnCorrectNumberOfItems() {
            List<EventLogItem> result = TestDataGenerator.generateBatch(5);
            assertEquals(5, result.size());
        }

        @Test
        @DisplayName("should generate items with sequential event names and timestamps")
        void shouldGenerateItemsWithSequentialData() {
            List<EventLogItem> result = TestDataGenerator.generateBatch(3);
            assertEquals("Event_0", result.get(0).getEvent());
            assertEquals("Event_1", result.get(1).getEvent());
            assertEquals("Event_2", result.get(2).getEvent());
            assertEquals(TestDataGenerator.DEFAULT_DATE_TIME, result.get(0).getDateTime());
            assertEquals(TestDataGenerator.DEFAULT_DATE_TIME.plusSeconds(2), result.get(2).getDateTime());
        }

        @Test
        @DisplayName("should throw NullPointerException for null baseDateTime")
        void shouldThrowForNullBaseDateTime() {
            assertThrows(NullPointerException.class, () -> TestDataGenerator.generateBatch(1, null));
        }
    }

    @Nested
    @DisplayName("Builder")
    class BuilderTest {

        @Test
        @DisplayName("should throw when fileName is null")
        void shouldThrowWhenFileNameIsNull() {
            var builder = TestDataGenerator.builder();
            assertThrows(NullPointerException.class, () -> builder.fileName(null));
        }

        @Test
        @DisplayName("should throw when dateTime is null")
        void shouldThrowWhenDateTimeIsNull() {
            var builder = TestDataGenerator.builder();
            assertThrows(NullPointerException.class, () -> builder.dateTime(null));
        }


        @Test
        @DisplayName("should throw when transactionStatus is null")
        void shouldThrowWhenTransactionStatusIsNull() {
            var builder = TestDataGenerator.builder();
            assertThrows(NullPointerException.class, () -> builder.transactionStatus(null));
        }

        @Test
        @DisplayName("should throw when build called twice")
        void shouldThrowWhenBuildCalledTwice() {
            var builder = TestDataGenerator.builder();
            builder.build();
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        @DisplayName("should throw when setter called after build")
        void shouldThrowWhenSetterCalledAfterBuild() {
            var builder = TestDataGenerator.builder();
            builder.build();
            assertThrows(IllegalStateException.class, () -> builder.comment("test"));
        }

        @Test
        @DisplayName("should build item with custom fields")
        void shouldBuildItemWithCustomFields() {
            LocalDateTime customDate = LocalDateTime.of(2025, 6, 1, 12, 0);
            EventLogItem item = TestDataGenerator.builder()
                    .fileName("custom.lgp")
                    .dateTime(customDate)
                    .severity(Severity.ERROR)
                    .event("CustomEvent")
                    .user("CustomUser")
                    .computer("CustomPC")
                    .comment("Test comment")
                    .transactionStatus(TransactionStatus.ROLLED_BACK)
                    .build();

            assertEquals("custom.lgp", item.getFileName());
            assertEquals(customDate, item.getDateTime());
            assertEquals(Severity.ERROR, item.getSeverity());
            assertEquals("CustomEvent", item.getEvent());
            assertEquals("CustomUser", item.getUser());
            assertEquals("CustomPC", item.getComputer());
            assertEquals("Test comment", item.getComment());
            assertEquals(TransactionStatus.ROLLED_BACK, item.getTransactionStatus());
        }
    }

    @Nested
    @DisplayName("createMinimal")
    class CreateMinimalTest {

        @Test
        @DisplayName("should create item with default values")
        void shouldCreateItemWithDefaults() {
            EventLogItem item = TestDataGenerator.createMinimal();
            assertEquals("test.lgp", item.getFileName());
            assertEquals(TestDataGenerator.DEFAULT_DATE_TIME, item.getDateTime());
            assertEquals(Severity.INFORMATION, item.getSeverity());
            assertEquals("TestEvent", item.getEvent());
            assertEquals(TransactionStatus.COMMITTED, item.getTransactionStatus());
        }
    }
}
