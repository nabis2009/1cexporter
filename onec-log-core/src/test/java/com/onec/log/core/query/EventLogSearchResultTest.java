package com.onec.log.core.query;

import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventLogSearchResultTest {

    @Test
    void shouldCreateResultWithItems() {
        var items = List.of(createTestItem());
        var result = new EventLogSearchResult(items, 100, 0, 50);

        assertThat(result.items()).hasSize(1);
        assertThat(result.totalCount()).isEqualTo(100);
        assertThat(result.offset()).isZero();
        assertThat(result.limit()).isEqualTo(50);
    }

    @Test
    void hasMoreShouldReturnTrueWhenMoreResultsExist() {
        var result = new EventLogSearchResult(List.of(createTestItem()), 10, 0, 50);

        assertThat(result.hasMore()).isTrue();
    }

    @Test
    void hasMoreShouldReturnFalseWhenNoMoreResults() {
        var result = new EventLogSearchResult(List.of(createTestItem()), 1, 0, 50);

        assertThat(result.hasMore()).isFalse();
    }

    @Test
    void hasMoreShouldReturnFalseForEmptyResult() {
        var result = EventLogSearchResult.empty(0, 50);

        assertThat(result.hasMore()).isFalse();
    }

    @Test
    void hasMoreShouldAccountForOffset() {
        var items = List.of(createTestItem());
        var result = new EventLogSearchResult(items, 5, 4, 50);

        assertThat(result.hasMore()).isFalse();
    }

    @Test
    void emptyShouldCreateResultWithNoItems() {
        var result = EventLogSearchResult.empty(10, 25);

        assertThat(result.items()).isEmpty();
        assertThat(result.totalCount()).isZero();
        assertThat(result.offset()).isEqualTo(10);
        assertThat(result.limit()).isEqualTo(25);
        assertThat(result.hasMore()).isFalse();
    }

    @Test
    void shouldDefensivelyCopyItemsList() {
        var mutableList = new ArrayList<>(List.of(createTestItem()));
        var result = new EventLogSearchResult(mutableList, 1, 0, 50);

        mutableList.add(createTestItem());

        assertThat(result.items()).hasSize(1);
    }

    @Test
    void itemsListShouldBeUnmodifiable() {
        var result = new EventLogSearchResult(List.of(createTestItem()), 1, 0, 50);
        var items = result.items();
        var newItem = createTestItem();

        assertThatThrownBy(() -> items.add(newItem))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void shouldRejectNullItems() {
        assertThatThrownBy(() -> new EventLogSearchResult(null, 0, 0, 50))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("items");
    }

    @Test
    void shouldRejectNegativeTotalCount() {
        var items = List.<EventLogItem>of();
        assertThatThrownBy(() -> new EventLogSearchResult(items, -1, 0, 50))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("totalCount");
    }

    @Test
    void shouldRejectNegativeOffset() {
        var items = List.<EventLogItem>of();
        assertThatThrownBy(() -> new EventLogSearchResult(items, 0, -1, 50))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("offset");
    }

    @Test
    void shouldRejectZeroLimit() {
        var items = List.<EventLogItem>of();
        assertThatThrownBy(() -> new EventLogSearchResult(items, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void shouldRejectNegativeLimit() {
        var items = List.<EventLogItem>of();
        assertThatThrownBy(() -> new EventLogSearchResult(items, 0, 0, -10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    private static EventLogItem createTestItem() {
        return new EventLogItem(
                "test.lgp", 100L, 50L, 1L,
                LocalDateTime.of(2024, 1, 15, 10, 0),
                TransactionStatus.COMMITTED,
                LocalDateTime.of(2024, 1, 15, 9, 59),
                1L, "uuid", "admin", "server01",
                "1CV8", 1L, "Data.Write",
                Severity.INFORMATION, "test comment",
                "meta-uuid", "Document.Invoice",
                "data", "presentation",
                "server", 1541, 1560, 42L
        );
    }
}
