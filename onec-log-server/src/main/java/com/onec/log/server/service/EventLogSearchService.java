package com.onec.log.server.service;

import com.onec.log.core.EventLogQueryService;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.core.query.EventLogSearchCriteria;
import com.onec.log.core.query.EventLogSearchResult;
import com.onec.log.core.query.SortField;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.onec.log.starter.OnecLogProperties;

import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Service
public class EventLogSearchService {

    private static final Logger log = LoggerFactory.getLogger(EventLogSearchService.class);
    private static final int MAX_EXPORT_LIMIT = EventLogSearchCriteria.MAX_LIMIT;

    private final Optional<EventLogQueryService> queryService;
    private final int maxExportRecords;

    public EventLogSearchService(Optional<EventLogQueryService> queryService,
                                 OnecLogProperties properties) {
        this.queryService = Objects.requireNonNull(queryService);
        this.maxExportRecords = Objects.requireNonNull(properties).getQuery().getMaxExportRecords();
        if (queryService.isEmpty()) {
            log.warn("No EventLogQueryService configured: search and export will return empty results");
        }
    }

    public EventLogPageDto search(int page, int size, String level, String module,
                                  String event, String from, String to) {
        if (queryService.isEmpty()) {
            log.warn("Search requested but no QueryService is available");
            return emptyPage(page, size);
        }

        EventLogSearchCriteria criteria = buildCriteria(level, module, event, from, to,
                page * size, size);

        try {
            EventLogSearchResult result = queryService.get().searchEvents(criteria).join();
            return toPageDto(result, page, size);
        } catch (CompletionException e) {
            throw unwrapCompletionException(e);
        }
    }

    /**
     * Exports events in batches, invoking the consumer for each batch to enable
     * streaming writes without accumulating all results in memory.
     *
     * <p>Fetches events in pages of {@link EventLogSearchCriteria#MAX_LIMIT} size,
     * converting each page to DTOs and passing to the consumer before requesting
     * the next page. This keeps memory usage bounded regardless of total result count.
     *
     * @param level    severity filter; may be null
     * @param module   metadata filter; may be null
     * @param event    event type filter; may be null
     * @param from     start date in ISO-8601 format; may be null
     * @param to       end date in ISO-8601 format; may be null
     * @param batchConsumer receives each batch of DTOs for streaming output
     */
    public void exportBatched(String level, String module, String event,
                              String from, String to,
                              Consumer<List<EventLogEntryDto>> batchConsumer) {
        Objects.requireNonNull(batchConsumer, "batchConsumer must not be null");

        if (queryService.isEmpty()) {
            log.warn("Export requested but no QueryService is available");
            return;
        }

        int offset = 0;
        int totalExported = 0;
        boolean hasMore = true;

        while (hasMore) {
            int remaining = maxExportRecords > 0 ? maxExportRecords - totalExported : MAX_EXPORT_LIMIT;
            if (remaining <= 0) {
                log.info("Export limit reached: maxExportRecords={}, totalExported={}", maxExportRecords, totalExported);
                break;
            }
            int batchSize = Math.min(MAX_EXPORT_LIMIT, remaining);

            EventLogSearchCriteria criteria = buildCriteria(level, module, event, from, to,
                    offset, batchSize);

            EventLogSearchResult result;
            try {
                result = queryService.get().searchEvents(criteria).join();
            } catch (CompletionException e) {
                throw unwrapCompletionException(e);
            }

            List<EventLogEntryDto> batch = result.items().stream()
                    .map(this::toEntryDto)
                    .toList();

            if (!batch.isEmpty()) {
                batchConsumer.accept(batch);
            }

            totalExported += result.items().size();
            hasMore = result.hasMore();
            offset += result.items().size();
        }
    }

    EventLogSearchCriteria buildCriteria(String level, String module, String event,
                                         String from, String to,
                                         int offset, int limit) {
        EventLogSearchCriteria.Builder builder = EventLogSearchCriteria.builder()
                .offset(offset)
                .limit(limit)
                .sortField(SortField.DATE_TIME)
                .sortAscending(false);

        if (level != null && !level.isBlank()) {
            builder.severity(Severity.fromValue(level)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Unknown severity level: '%s'. Valid values: %s".formatted(
                                    level, Arrays.toString(Severity.values())))));
        }
        if (module != null && !module.isBlank()) {
            builder.metadata(module);
        }
        if (event != null && !event.isBlank()) {
            builder.event(event);
        }
        if (from != null && !from.isBlank()) {
            builder.dateTimeFrom(parseDateTime(from, "from"));
        }
        if (to != null && !to.isBlank()) {
            builder.dateTimeTo(parseDateTime(to, "to"));
        }

        return builder.build();
    }

    private static LocalDateTime parseDateTime(String value, String parameterName) {
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw new DateTimeParseException(
                    "Invalid '%s' date format. Expected ISO-8601: %s".formatted(parameterName, value),
                    value, e.getErrorIndex(), e);
        }
    }

    private EventLogPageDto toPageDto(EventLogSearchResult result, int page, int size) {
        List<EventLogEntryDto> items = result.items().stream()
                .map(this::toEntryDto)
                .toList();

        int totalPages = size > 0 ? (int) Math.ceil((double) result.totalCount() / size) : 0;

        return EventLogPageDto.builder()
                .items(items)
                .totalItems(result.totalCount())
                .page(page)
                .pageSize(size)
                .totalPages(totalPages)
                .build();
    }

    EventLogEntryDto toEntryDto(EventLogItem item) {
        return EventLogEntryDto.builder()
                .dateTime(item.getDateTime().toString())
                .level(item.getSeverity().getValue())
                .event(item.getEvent())
                .module(item.getMetadata())
                .user(item.getUser())
                .status(item.getTransactionStatus().getValue())
                .comment(item.getComment())
                .build();
    }

    static EventLogPageDto emptyPage(int page, int size) {
        return EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(page)
                .pageSize(size)
                .totalPages(0)
                .build();
    }

    private static RuntimeException unwrapCompletionException(CompletionException e) {
        Throwable cause = e.getCause();

        if (cause instanceof TimeoutException te) {
            log.warn("Query timed out: {}", te.getMessage());
            log.debug("Timeout details", te);
            return new StorageTimeoutException("Storage query timed out", te);
        }
        if (cause instanceof StorageUnavailableException sue) {
            log.warn("Query rejected: storage temporarily unavailable: {}", sue.getMessage());
            log.debug("Storage unavailable details", sue);
            return sue;
        }
        if (cause instanceof StorageException se) {
            log.error("Query failed: {}", se.getMessage(), se);
            return se;
        }

        log.error("Unexpected error during query: {}", e.getMessage(), e);
        return e;
    }
}
