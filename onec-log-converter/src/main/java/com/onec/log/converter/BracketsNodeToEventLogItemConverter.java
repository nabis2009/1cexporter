package com.onec.log.converter;

import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.PoisonPositions;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionTimeoutException;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
public class BracketsNodeToEventLogItemConverter implements EventLogConverter {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final LocalDateTime MIN_DATE_TIME = LocalDateTime.of(1, 1, 1, 0, 0);
    private static final long DEFAULT_REFERENCE_RESOLUTION_TIMEOUT_SECONDS = 5;

    private static final int MIN_EVENT_FIELDS = 17;
    private static final int HEXADECIMAL_RADIX = 16;
    private static final int TRANSACTION_TIME_DIVISOR = 10000;
    private static final int MIN_TRANSACTION_ELEMENTS = 2;

    private final EventLogReferenceProvider referenceProvider;
    private final EventPresentationMapper presentationMapper;
    private final ZoneId timeZone;
    private final LocalDateTime skipEventsBeforeDate;
    private final ExecutorService executorService;
    private final boolean ownsExecutor;
    private final long referenceResolutionTimeoutSeconds;
    private final ConverterMetrics converterMetrics;
    private final PoisonPositions poisonPositions;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final AtomicLong skippedInsufficientFields = new AtomicLong();
    private final AtomicLong skippedBeforeDate = new AtomicLong();
    private final AtomicLong failedConversions = new AtomicLong();

    public BracketsNodeToEventLogItemConverter(EventLogReferenceProvider referenceProvider,
                                               ZoneId timeZone,
                                               LocalDateTime skipEventsBeforeDate,
                                               EventPresentationMapper presentationMapper) {
        this(referenceProvider, timeZone, skipEventsBeforeDate, null,
                DEFAULT_REFERENCE_RESOLUTION_TIMEOUT_SECONDS, presentationMapper, null, PoisonPositions.NONE);
    }

    public BracketsNodeToEventLogItemConverter(EventLogReferenceProvider referenceProvider,
                                               ZoneId timeZone,
                                               LocalDateTime skipEventsBeforeDate,
                                               ExecutorService executorService,
                                               long referenceResolutionTimeoutSeconds,
                                               EventPresentationMapper presentationMapper,
                                               ConverterMetrics converterMetrics) {
        this(referenceProvider, timeZone, skipEventsBeforeDate, executorService,
                referenceResolutionTimeoutSeconds, presentationMapper, converterMetrics, PoisonPositions.NONE);
    }

    public BracketsNodeToEventLogItemConverter(EventLogReferenceProvider referenceProvider,
                                               ZoneId timeZone,
                                               LocalDateTime skipEventsBeforeDate,
                                               ExecutorService executorService,
                                               long referenceResolutionTimeoutSeconds,
                                               EventPresentationMapper presentationMapper,
                                               ConverterMetrics converterMetrics,
                                               PoisonPositions poisonPositions) {
        this.referenceProvider = Objects.requireNonNull(referenceProvider, "referenceProvider must not be null");
        this.presentationMapper = Objects.requireNonNull(presentationMapper, "presentationMapper must not be null");
        this.timeZone = Objects.requireNonNull(timeZone, "timeZone must not be null");
        this.skipEventsBeforeDate = skipEventsBeforeDate;
        if (referenceResolutionTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "referenceResolutionTimeoutSeconds must be positive, got: " + referenceResolutionTimeoutSeconds);
        }
        this.referenceResolutionTimeoutSeconds = referenceResolutionTimeoutSeconds;
        this.ownsExecutor = (executorService == null);
        this.executorService = ownsExecutor ? Executors.newVirtualThreadPerTaskExecutor() : executorService;
        this.converterMetrics = converterMetrics != null ? converterMetrics : ConverterMetrics.NOOP;
        this.poisonPositions = poisonPositions != null ? poisonPositions : PoisonPositions.NONE;
    }

    private record ReferenceIds(
            int userId,
            int computerId,
            int applicationId,
            int eventId,
            int metadataId,
            int serverId,
            int mainPortId,
            int addPortId
    ) {}

    private record ResolvedReferences(
            ReferencedObject user,
            String computer,
            String application,
            String event,
            ReferencedObject metadata,
            String server,
            String mainPort,
            String addPort
    ) {}

    private record ParsedTransactionData(LocalDateTime dateTime, long number) {
        static final ParsedTransactionData EMPTY = new ParsedTransactionData(null, 0L);
    }

    @Override
    public Optional<EventLogItem> convert(BracketsNode parsedData, String fileName, long endPosition, long lgfEndPosition, CancellationToken cancellationToken) {
        if (closed.get()) {
            throw new IllegalStateException("Converter is already closed");
        }
        if (parsedData.getCount() < MIN_EVENT_FIELDS) {
            skippedInsufficientFields.incrementAndGet();
            return Optional.empty();
        }

        long convertStart = System.nanoTime();
        try {
            LocalDateTime dateTime = parseEventDateTime(parsedData.get(EventLogField.DATE_TIME.index()));
            if (dateTime == null) {
                failedConversions.incrementAndGet();
                converterMetrics.recordConversionFailure(fileName);
                return Optional.empty();
            }

            if (skipEventsBeforeDate != null && dateTime.isBefore(skipEventsBeforeDate)) {
                skippedBeforeDate.incrementAndGet();
                return Optional.empty();
            }

            // Poison record: reference resolution for this exact event has repeatedly timed out
            // across session restarts. Skip it (deliberate, bounded single-event loss) instead of
            // looping forever. Loud so the operator can fix the underlying .lgf.
            if (poisonPositions.contains(fileName, endPosition)) {
                converterMetrics.recordPoisonSkipped(fileName);
                log.error("Skipping poison event in file '{}' at position {}: reference resolution "
                        + "repeatedly timed out; the event is dropped", fileName, endPosition);
                return Optional.empty();
            }

            TransactionStatus transactionStatus = parseTransactionStatus(parsedData);
            ParsedTransactionData transData = parseTransactionData(parsedData);

            ReferenceIds ids = new ReferenceIds(
                    parsedData.get(EventLogField.USER_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.COMPUTER_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.APPLICATION_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.EVENT_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.METADATA_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.SERVER_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.MAIN_PORT_ID.index()).asInt().orElse(0),
                    parsedData.get(EventLogField.ADD_PORT_ID.index()).asInt().orElse(0)
            );

            ResolvedReferences refs = resolveReferencesInParallel(ids, fileName, endPosition, cancellationToken);

            String applicationPresentation = presentationMapper.getApplicationPresentation(refs.application());
            String event = presentationMapper.getEventPresentation(refs.event());

            String severityStr = parsedData.get(EventLogField.SEVERITY.index()).asString();
            Severity severity = EventPresentationMapper.getSeverity(severityStr);

            String comment = parsedData.get(EventLogField.COMMENT.index()).asString();
            String commentValue = comment != null ? comment : "";

            String dataValue = EventPresentationMapper.getData(parsedData.get(EventLogField.DATA.index())).trim();

            String dataPresentation = parsedData.get(EventLogField.DATA_PRESENTATION.index()).asString();
            String dataPresentationValue = dataPresentation != null ? dataPresentation : "";

            long connection = parsedData.get(EventLogField.CONNECTION.index()).asLong().orElse(0L);
            int mainPort = parsePort(refs.mainPort());
            int addPort = parsePort(refs.addPort());
            long session = parsedData.get(EventLogField.SESSION.index()).asLong().orElse(0L);

            return Optional.of(new EventLogItem(
                    fileName,
                    endPosition,
                    lgfEndPosition,
                    0L,
                    dateTime,
                    transactionStatus,
                    transData.dateTime(),
                    transData.number(),
                    refs.user().uuid(),
                    refs.user().value(),
                    refs.computer(),
                    applicationPresentation,
                    connection,
                    event,
                    severity,
                    commentValue,
                    refs.metadata().uuid(),
                    refs.metadata().value(),
                    dataValue,
                    dataPresentationValue,
                    refs.server(),
                    mainPort,
                    addPort,
                    session
            ));
        } catch (ReferenceResolutionTimeoutException e) {
            // A resolution timeout is transient, not a malformed event: do NOT turn it into an
            // empty result (which the reader would silently skip). Propagate so the exporter
            // session restarts and re-reads this event from the persisted cursor (at-least-once).
            // The metric was already recorded at the throw site.
            throw e;
        } catch (LogParseException e) {
            failedConversions.incrementAndGet();
            converterMetrics.recordConversionFailure(fileName);
            log.warn("Failed to convert event from file '{}' at position {}: {}",
                    fileName, endPosition, e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            failedConversions.incrementAndGet();
            converterMetrics.recordConversionFailure(fileName);
            log.error("Unexpected error converting event from file '{}' at position {}",
                    fileName, endPosition, e);
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        } finally {
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - convertStart);
            converterMetrics.recordConversionDuration(fileName, durationMs);
        }
    }

    private TransactionStatus parseTransactionStatus(BracketsNode parsedData) {
        String transactionStatusStr = parsedData.get(EventLogField.TRANSACTION_STATUS.index()).asString();
        return EventPresentationMapper.getTransactionStatus(transactionStatusStr);
    }

    private ParsedTransactionData parseTransactionData(BracketsNode parsedData) {
        BracketsNode transactionData = parsedData.get(EventLogField.TRANSACTION_DATA.index());
        if (transactionData == null || transactionData.getCount() < MIN_TRANSACTION_ELEMENTS) {
            log.debug("Malformed transaction data: expected at least {} elements", MIN_TRANSACTION_ELEMENTS);
            return ParsedTransactionData.EMPTY;
        }
        LocalDateTime dateTime = parseTransactionDateTime(transactionData);
        long number = parseTransactionNumber(transactionData);
        return new ParsedTransactionData(dateTime, number);
    }

    private long parseTransactionNumber(BracketsNode transactionData) {
        String transNumStr = transactionData.get(EventLogField.TransactionData.NUMBER.index()).asString();
        if (transNumStr != null && !transNumStr.isBlank()) {
            String trimmed = transNumStr.trim();
            try {
                return Long.parseLong(trimmed, HEXADECIMAL_RADIX);
            } catch (NumberFormatException _) {
                log.debug("Invalid transaction number format: '{}'", transNumStr);
            }
        }
        return 0L;
    }

    private LocalDateTime parseTransactionDateTime(BracketsNode transactionData) {
        String transDateStr = transactionData.get(EventLogField.TransactionData.DATE.index()).asString();
        if (transDateStr != null && !transDateStr.isBlank()) {
            String trimmed = transDateStr.trim();
            try {
                long transDateSeconds = Long.parseLong(trimmed, HEXADECIMAL_RADIX) / TRANSACTION_TIME_DIVISOR;
                LocalDateTime transactionDate = MIN_DATE_TIME.plusSeconds(transDateSeconds);
                return transactionDate.equals(MIN_DATE_TIME)
                        ? transactionDate
                        : toUtc(timeZone, transactionDate);
            } catch (NumberFormatException _) {
                log.debug("Invalid transaction date format: '{}'", transDateStr);
            }
        }
        return null;
    }

    private int parsePort(String portStr) {
        if (portStr != null && !portStr.isBlank()) {
            String trimmed = portStr.trim();
            try {
                return Integer.parseInt(trimmed);
            } catch (NumberFormatException _) {
                log.debug("Invalid port format: '{}'", portStr);
            }
        }
        return 0;
    }

    private ResolvedReferences resolveReferencesInParallel(ReferenceIds ids, String fileName, long endPosition,
                                                           CancellationToken cancellationToken) {
        ResolvedReferences cached = tryResolveSynchronously(ids);
        if (cached != null) {
            return cached;
        }

        // Combined token: the resolution tasks observe cancellation either from the caller OR
        // from a local timeout flag. On timeout we set localCancel so the in-flight tasks (which
        // check isCancellationRequested() inside LgfReader.readTill) return promptly and release
        // the LgfReader write-lock, instead of lingering and cascading timeouts onto later events.
        AtomicBoolean localCancel = new AtomicBoolean(false);
        CancellationToken combined = () -> cancellationToken.isCancellationRequested() || localCancel.get();

        var userFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveUser(ids.userId(), combined), executorService);
        var computerFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveComputer(ids.computerId(), combined), executorService);
        var applicationFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveApplication(ids.applicationId(), combined), executorService);
        var eventFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveEvent(ids.eventId(), combined), executorService);
        var metadataFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveMetadata(ids.metadataId(), combined), executorService);
        var serverFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveServer(ids.serverId(), combined), executorService);
        var mainPortFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveMainPort(ids.mainPortId(), combined), executorService);
        var addPortFuture = CompletableFuture.supplyAsync(
                () -> referenceProvider.resolveAddPort(ids.addPortId(), combined), executorService);

        List<CompletableFuture<?>> allFutures = List.of(
                userFuture, computerFuture, applicationFuture, eventFuture,
                metadataFuture, serverFuture, mainPortFuture, addPortFuture);

        try {
            CompletableFuture.allOf(allFutures.toArray(CompletableFuture[]::new))
                    .get(referenceResolutionTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            localCancel.set(true);       // the real stop signal for the in-flight tasks
            cancelAllFutures(allFutures); // cosmetic for CompletableFuture (does NOT interrupt running tasks)
            converterMetrics.recordReferenceTimeout(fileName);
            throw new ReferenceResolutionTimeoutException(fileName, endPosition, e);
        } catch (InterruptedException e) {
            localCancel.set(true);
            cancelAllFutures(allFutures);
            Thread.currentThread().interrupt();
            throw new LogParseException("Reference resolution was interrupted", e);
        } catch (Exception e) {
            localCancel.set(true);
            cancelAllFutures(allFutures);
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new LogParseException("Failed to resolve references", cause != null ? cause : e);
        }

        return new ResolvedReferences(
                userFuture.join(),
                computerFuture.join(),
                applicationFuture.join(),
                eventFuture.join(),
                metadataFuture.join(),
                serverFuture.join(),
                mainPortFuture.join(),
                addPortFuture.join()
        );
    }

    private ResolvedReferences tryResolveSynchronously(ReferenceIds ids) {
        var user = referenceProvider.tryCachedUser(ids.userId());
        if (user == null) return null;
        var computer = referenceProvider.tryCachedComputer(ids.computerId());
        if (computer == null) return null;
        var application = referenceProvider.tryCachedApplication(ids.applicationId());
        if (application == null) return null;
        var event = referenceProvider.tryCachedEvent(ids.eventId());
        if (event == null) return null;
        var metadata = referenceProvider.tryCachedMetadata(ids.metadataId());
        if (metadata == null) return null;
        var server = referenceProvider.tryCachedServer(ids.serverId());
        if (server == null) return null;
        var mainPort = referenceProvider.tryCachedMainPort(ids.mainPortId());
        if (mainPort == null) return null;
        var addPort = referenceProvider.tryCachedAddPort(ids.addPortId());
        if (addPort == null) return null;
        return new ResolvedReferences(user, computer, application, event, metadata, server, mainPort, addPort);
    }

    // NOTE: for CompletableFuture, cancel(true) does NOT interrupt a running supplyAsync task —
    // it only completes the future exceptionally. The actual stop signal is the localCancel flag
    // wired into the combined CancellationToken (see resolveReferencesInParallel). Do not rely on
    // this call to halt in-flight resolution.
    private void cancelAllFutures(List<CompletableFuture<?>> futures) {
        futures.forEach(f -> f.cancel(true));
    }

    private LocalDateTime parseEventDateTime(BracketsNode dateNode) {
        try {
            String dateStr = dateNode.asString();
            if (dateStr == null) {
                log.warn("Event date is null, skipping event");
                return null;
            }
            LocalDateTime localDt = LocalDateTime.parse(dateStr, DATE_FORMATTER);
            return toUtc(timeZone, localDt);
        } catch (DateTimeParseException _) {
            log.warn("Invalid event date format: '{}', skipping event", dateNode.asString());
            return null;
        }
    }

    private LocalDateTime toUtc(ZoneId zoneId, LocalDateTime dateTime) {
        return dateTime.atZone(zoneId)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    /** @apiNote Exposed for tests only — internal counter of items skipped for insufficient fields. */
    public long getSkippedInsufficientFields() {
        return skippedInsufficientFields.get();
    }

    /** @apiNote Exposed for tests only — internal counter of items skipped by the date filter. */
    public long getSkippedBeforeDate() {
        return skippedBeforeDate.get();
    }

    /** @apiNote Exposed for tests only — internal counter of failed conversions. */
    public long getFailedConversions() {
        return failedConversions.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (ownsExecutor) {
            executorService.close();
            log.debug("BracketsNodeToEventLogItemConverter ExecutorService shut down.");
        }
    }
}
