package com.onec.log.core.query;

import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventLogSearchCriteriaTest {

    @Test
    void defaultsShouldCreateCriteriaWithNoFilters() {
        var criteria = EventLogSearchCriteria.defaults();

        assertThat(criteria.dateTimeFrom()).isNull();
        assertThat(criteria.dateTimeTo()).isNull();
        assertThat(criteria.severity()).isNull();
        assertThat(criteria.transactionStatus()).isNull();
        assertThat(criteria.user()).isNull();
        assertThat(criteria.computer()).isNull();
        assertThat(criteria.application()).isNull();
        assertThat(criteria.event()).isNull();
        assertThat(criteria.comment()).isNull();
        assertThat(criteria.metadata()).isNull();
        assertThat(criteria.data()).isNull();
        assertThat(criteria.session()).isNull();
        assertThat(criteria.connection()).isNull();
        assertThat(criteria.server()).isNull();
        assertThat(criteria.sortField()).isNull();
        assertThat(criteria.offset()).isZero();
        assertThat(criteria.limit()).isEqualTo(EventLogSearchCriteria.DEFAULT_LIMIT);
        assertThat(criteria.sortAscending()).isFalse();
    }

    @Test
    void shouldAcceptValidPaginationParameters() {
        var criteria = EventLogSearchCriteria.builder()
                .offset(10)
                .limit(100)
                .sortAscending(true)
                .build();

        assertThat(criteria.offset()).isEqualTo(10);
        assertThat(criteria.limit()).isEqualTo(100);
        assertThat(criteria.sortAscending()).isTrue();
    }

    @Test
    void shouldAcceptMaxLimit() {
        var criteria = EventLogSearchCriteria.builder()
                .limit(EventLogSearchCriteria.MAX_LIMIT)
                .build();

        assertThat(criteria.limit()).isEqualTo(EventLogSearchCriteria.MAX_LIMIT);
    }

    @Test
    void shouldAcceptAllFilterFields() {
        var from = LocalDateTime.of(2024, 1, 1, 0, 0);
        var to = LocalDateTime.of(2024, 12, 31, 23, 59);

        var criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(from)
                .dateTimeTo(to)
                .severity(Severity.ERROR)
                .transactionStatus(TransactionStatus.COMMITTED)
                .user("admin")
                .computer("server01")
                .application("1CV8")
                .event("Data.Write")
                .comment("test comment")
                .metadata("Document.Invoice")
                .data("some data")
                .session(42L)
                .offset(5)
                .limit(25)
                .sortField(SortField.DATE_TIME)
                .sortAscending(true)
                .build();

        assertThat(criteria.dateTimeFrom()).isEqualTo(from);
        assertThat(criteria.dateTimeTo()).isEqualTo(to);
        assertThat(criteria.severity()).isEqualTo(Severity.ERROR);
        assertThat(criteria.transactionStatus()).isEqualTo(TransactionStatus.COMMITTED);
        assertThat(criteria.user()).isEqualTo("admin");
        assertThat(criteria.computer()).isEqualTo("server01");
        assertThat(criteria.application()).isEqualTo("1CV8");
        assertThat(criteria.event()).isEqualTo("Data.Write");
        assertThat(criteria.comment()).isEqualTo("test comment");
        assertThat(criteria.metadata()).isEqualTo("Document.Invoice");
        assertThat(criteria.data()).isEqualTo("some data");
        assertThat(criteria.session()).isEqualTo(42L);
        assertThat(criteria.offset()).isEqualTo(5);
        assertThat(criteria.limit()).isEqualTo(25);
        assertThat(criteria.sortField()).isEqualTo(SortField.DATE_TIME);
        assertThat(criteria.sortAscending()).isTrue();
    }

    @Test
    void shouldAcceptSortFieldEnum() {
        var criteria = EventLogSearchCriteria.builder()
                .sortField(SortField.SEVERITY)
                .build();

        assertThat(criteria.sortField()).isEqualTo(SortField.SEVERITY);
    }

    @Test
    void shouldRejectNegativeOffset() {
        assertThatThrownBy(() -> new EventLogSearchCriteria(
                null, null, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                -1, 50, null, false
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("offset");
    }

    @Test
    void shouldRejectZeroLimit() {
        assertThatThrownBy(() -> new EventLogSearchCriteria(
                null, null, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                0, 0, null, false
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void shouldRejectNegativeLimit() {
        assertThatThrownBy(() -> new EventLogSearchCriteria(
                null, null, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                0, -5, null, false
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void shouldRejectLimitExceedingMax() {
        assertThatThrownBy(() -> new EventLogSearchCriteria(
                null, null, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                0, EventLogSearchCriteria.MAX_LIMIT + 1, null, false
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void shouldRejectDateTimeFromAfterDateTimeTo() {
        var from = LocalDateTime.of(2024, 12, 31, 23, 59);
        var to = LocalDateTime.of(2024, 1, 1, 0, 0);

        assertThatThrownBy(() -> new EventLogSearchCriteria(
                from, to, null, null,
                null, null, null, null,
                null, null, null, null,
                null, null,
                0, 50, null, false
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dateTimeFrom must not be after dateTimeTo");
    }

    @Test
    void shouldAcceptEqualDateTimeFromAndDateTimeTo() {
        var dateTime = LocalDateTime.of(2024, 6, 15, 12, 0);

        var criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(dateTime)
                .dateTimeTo(dateTime)
                .build();

        assertThat(criteria.dateTimeFrom()).isEqualTo(dateTime);
        assertThat(criteria.dateTimeTo()).isEqualTo(dateTime);
    }

    @Test
    void shouldAcceptNullDateTimeFrom() {
        var to = LocalDateTime.of(2024, 12, 31, 23, 59);

        var criteria = EventLogSearchCriteria.builder()
                .dateTimeTo(to)
                .build();

        assertThat(criteria.dateTimeFrom()).isNull();
        assertThat(criteria.dateTimeTo()).isEqualTo(to);
    }

    @Test
    void shouldAcceptNullDateTimeTo() {
        var from = LocalDateTime.of(2024, 1, 1, 0, 0);

        var criteria = EventLogSearchCriteria.builder()
                .dateTimeFrom(from)
                .build();

        assertThat(criteria.dateTimeFrom()).isEqualTo(from);
        assertThat(criteria.dateTimeTo()).isNull();
    }

    @Test
    void builderShouldHaveCorrectDefaults() {
        var criteria = EventLogSearchCriteria.builder().build();

        assertThat(criteria.offset()).isZero();
        assertThat(criteria.limit()).isEqualTo(EventLogSearchCriteria.DEFAULT_LIMIT);
        assertThat(criteria.sortAscending()).isFalse();
        assertThat(criteria.dateTimeFrom()).isNull();
        assertThat(criteria.dateTimeTo()).isNull();
        assertThat(criteria.severity()).isNull();
        assertThat(criteria.transactionStatus()).isNull();
        assertThat(criteria.user()).isNull();
        assertThat(criteria.computer()).isNull();
        assertThat(criteria.application()).isNull();
        assertThat(criteria.event()).isNull();
        assertThat(criteria.comment()).isNull();
        assertThat(criteria.metadata()).isNull();
        assertThat(criteria.data()).isNull();
        assertThat(criteria.session()).isNull();
        assertThat(criteria.connection()).isNull();
        assertThat(criteria.server()).isNull();
        assertThat(criteria.sortField()).isNull();
    }

    @Test
    void builderShouldRejectNegativeOffset() {
        var builder = EventLogSearchCriteria.builder().offset(-1);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("offset");
    }

    @Test
    void builderShouldRejectZeroLimit() {
        var builder = EventLogSearchCriteria.builder().limit(0);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("limit");
    }

    @Test
    void builderShouldRejectDateTimeFromAfterDateTimeTo() {
        var from = LocalDateTime.of(2024, 12, 31, 23, 59);
        var to = LocalDateTime.of(2024, 1, 1, 0, 0);
        var builder = EventLogSearchCriteria.builder().dateTimeFrom(from).dateTimeTo(to);

        assertThatThrownBy(builder::build)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dateTimeFrom must not be after dateTimeTo");
    }
}
