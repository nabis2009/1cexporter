package com.onec.log.converter;

import com.onec.log.model.BracketsNode;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.Severity;
import com.onec.log.model.TransactionStatus;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.PoisonPositions;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ConversionCancelledException;
import com.onec.log.core.exception.ConversionInterruptedException;
import com.onec.log.core.exception.ReferenceResolutionException;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
            // Every top-level node of an .lgp is an event; one this short is a broken record, and the
            // event is lost like any other failed conversion — counted and logged, not skipped quietly.
            skippedInsufficientFields.incrementAndGet();
            recordFailure(fileName);
            log.warn("Skipping malformed event in file '{}' at position {}: {} fields, at least {} expected",
                    fileName, endPosition, parsedData.getCount(), MIN_EVENT_FIELDS);
            return Optional.empty();
        }

        long convertStart = System.nanoTime();
        try {
            LocalDateTime dateTime = parseEventDateTime(parsedData.get(EventLogField.DATE_TIME.index()));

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
        } catch (ConversionInterruptedException e) {
            // Must precede the RuntimeException branch below, which is a supertype and would absorb
            // it. (Order relative to LogParseException is free: the two are siblings under
            // OnecLogException, so neither can swallow the other.) An interrupt is not a malformed
            // event: returning an empty result here would drop the event permanently, because the
            // cursor has already moved past it. Not counted as a conversion failure — nothing about
            // the event failed.
            throw e;
        } catch (ConversionCancelledException e) {
            // Must precede the RuntimeException branch below, like the interrupt above. The caller cancelled
            // while the references were being resolved, and the event is not built: its references may be
            // empty. Not a malformed event and not a failure — nothing to count; the reader returns no event,
            // and the next session reads this one again (#148).
            log.debug("Converting the event at position {} of file '{}' was cancelled; the event is read again",
                    endPosition, fileName);
            throw e;
        } catch (ReferenceResolutionException e) {
            // Must precede the RuntimeException branch below. The failures that end here — the .lgf could not be
            // read, its reader is disposed, a provider threw — once went to the two branches below and dropped the
            // event. It is not a malformed one: the record is fine, its references broke, and an empty result would
            // drop the event with the cursor past it. It goes on, the session fails, and the next one reads the
            // event again. Not counted as a conversion failure, and no poison record: skipping the event would not
            // cure the cause, and the next event with an uncached reference would break the same way (ADR-0017).
            // One line naming the event, without the stack trace: the manager logs that, with the failure.
            Throwable cause = e.getCause();
            log.error("Resolving the references of the event at position {} of file '{}' broke: {}: {}; "
                            + "the session fails and the event is read again",
                    endPosition, fileName, cause.getClass().getSimpleName(), cause.getMessage());
            throw e;
        } catch (LogParseException e) {
            recordFailure(fileName);
            log.warn("Failed to convert event from file '{}' at position {}: {}",
                    fileName, endPosition, e.getMessage());
            return Optional.empty();
        } catch (RuntimeException e) {
            // Narrowed from Exception: nothing here throws a checked exception, so the two catch the
            // same set today. The point is the boundary — after the branch above, a wider catch would
            // once again be able to absorb an interrupt.
            recordFailure(fileName);
            log.error("Unexpected error converting event from file '{}' at position {}",
                    fileName, endPosition, e);
            return Optional.empty();
        } catch (Error e) { // NOSONAR java:S1181 - logged and rethrown: the session fails, see below
            // Not a malformed event: an Error here speaks of the runtime or the .lgf, not of this record,
            // and an empty result would drop the event with the cursor already past it. It goes on as
            // itself, the session fails, and the next one reads the event again. Not counted as a
            // conversion failure, and no poison record either: skipping the event would not cure the
            // cause, and the next event with an uncached reference would break the same way (ADR-0016).
            // One line naming the event, without the stack trace: the manager logs that, with the failure.
            log.error("Converting the event at position {} of file '{}' broke: {}: {}; "
                            + "the session fails and the event is read again",
                    endPosition, fileName, e.getClass().getSimpleName(), e.getMessage());
            throw e;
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
        ResolvedReferences cached;
        try {
            cached = tryResolveSynchronously(ids);
        } catch (RuntimeException e) {
            // A provider's cache lookup broke: the same failure as a resolution task's, the same way out —
            // a cancellation included, which wins over it there too.
            throwIfCancelled(cancellationToken, fileName, endPosition, e);
            throw new ReferenceResolutionException(fileName, endPosition, e);
        }
        if (cached != null) {
            return cached;
        }

        // Combined token: the resolution tasks observe cancellation either from the caller OR
        // from a local flag. On timeout, and on the first Error of a task, we set localCancel so the
        // in-flight tasks (which check isCancellationRequested() inside LgfReader.readTill) return promptly
        // and release the LgfReader write-lock, instead of lingering and cascading timeouts onto later events.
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

        // allOf completes only once all eight tasks have, so an Error of one task waited for the rest: with a
        // neighbour hanging, it became a resolution timeout, past three restarts the event became a poison
        // record, and the Error itself was logged nowhere (ADR-0016). The first Error cuts the wait, and the
        // branch below cancels the neighbours. Any other failure still waits for all the tasks.
        try {
            CompletableFuture.anyOf(CompletableFuture.allOf(allFutures.toArray(CompletableFuture[]::new)),
                            firstErrorOf(allFutures))
                    .get(referenceResolutionTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            Error taskError = findError(allFutures);
            localCancel.set(true);       // the real stop signal for the in-flight tasks
            cancelAllFutures(allFutures); // cosmetic for CompletableFuture (does NOT interrupt running tasks)
            if (taskError != null) {
                throw taskError;
            }
            // A task that did not finish in time may have been waiting for the caller's cancellation: on a stop,
            // the timeout would count towards a poison record for an event that only has to be read again.
            throwIfCancelled(cancellationToken, fileName, endPosition, e);
            converterMetrics.recordReferenceTimeout(fileName);
            throw new ReferenceResolutionTimeoutException(fileName, endPosition, e);
        } catch (InterruptedException e) {
            localCancel.set(true);
            cancelAllFutures(allFutures);
            Thread.currentThread().interrupt();
            throwIfCancelled(cancellationToken, fileName, endPosition, e);
            // NOT a LogParseException: that is the "malformed event" channel, and convert() turns it
            // into an empty result, so an interrupted event was silently dropped with the cursor
            // already past it. An interrupt is infrastructure, like a resolution timeout — propagate.
            throw new ConversionInterruptedException("Reference resolution was interrupted", e);
        } catch (Exception e) {
            // Inspect allFutures BEFORE cancelAllFutures: if a sibling failed with a RuntimeException
            // to the left of a task that failed with an Error, allOf can complete with the sibling before
            // firstErrorOf's callback runs (#150). An Error from any completed task always wins.
            Throwable failure = selectFailure(e, allFutures);
            localCancel.set(true);
            cancelAllFutures(allFutures);
            // An Error goes on as itself, as one thrown on this thread does (convert, ADR-0016). Wrapped in
            // a LogParseException, it became a malformed event: dropped, with the cursor past it (#140).
            if (failure instanceof Error error) {
                throw error;
            }
            // A task may fail because of the cancellation itself; either way the event is read again.
            throwIfCancelled(cancellationToken, fileName, endPosition, failure);
            // Any other failure is one of the references, not of the record: the .lgf could not be read, its reader
            // is disposed, a provider threw. As a LogParseException it read as a malformed event, and the event was
            // dropped with the cursor past it (#147).
            throw new ReferenceResolutionException(fileName, endPosition, failure);
        }

        // The tasks see the caller's cancellation through the combined token and may end without having read what
        // they were asked for: LgfReader leaves its read early and answers with an empty value. An event built
        // from such answers went to storage with empty references and the cursor past it (#148).
        throwIfCancelled(cancellationToken, fileName, endPosition, null);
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

    /**
     * Throws {@link ConversionCancelledException} if the caller has cancelled: whatever the resolution ended
     * with — results, a failure or a timeout — it no longer decides the event. An {@link Error} is checked
     * before this and goes on as itself.
     *
     * @param replaced the failure or timeout the cancellation takes the place of, or {@code null}
     */
    private static void throwIfCancelled(CancellationToken cancellationToken, String fileName, long endPosition,
                                         Throwable replaced) {
        if (cancellationToken.isCancellationRequested()) {
            String message = "Resolving the references of the event at position " + endPosition + " of file '"
                    + fileName + "' was cancelled";
            throw replaced != null
                    ? new ConversionCancelledException(message, replaced)
                    : new ConversionCancelledException(message);
        }
    }

    // NOTE: for CompletableFuture, cancel(true) does NOT interrupt a running supplyAsync task —
    // it only completes the future exceptionally. The actual stop signal is the localCancel flag
    // wired into the combined CancellationToken (see resolveReferencesInParallel). Do not rely on
    // this call to halt in-flight resolution.
    private void cancelAllFutures(List<CompletableFuture<?>> futures) {
        futures.forEach(f -> f.cancel(true));
    }

    /**
     * Fails with the first {@link Error} any of the tasks ends with, and never completes otherwise. A
     * {@code supplyAsync} task reports what it threw wrapped in a {@link CompletionException}.
     */
    private static CompletableFuture<Void> firstErrorOf(List<CompletableFuture<?>> futures) {
        CompletableFuture<Void> firstError = new CompletableFuture<>();
        for (CompletableFuture<?> future : futures) {
            future.whenComplete((_, failure) -> {
                Throwable thrown = unwrapCompletion(failure);
                if (thrown instanceof Error error) {
                    firstError.completeExceptionally(error);
                }
            });
        }
        return firstError;
    }

    /**
     * Picks the failure to propagate when waiting on {@code futures} ended exceptionally (#150).
     * An {@link Error} on any already-failed future wins over a sibling's {@link Exception} even if
     * {@code allOf} completed with the sibling before {@link #firstErrorOf}'s callback ran.
     */
    static Throwable selectFailure(Throwable caught, List<? extends CompletableFuture<?>> futures) {
        Throwable cause = unwrapCompletion(caught.getCause() != null ? caught.getCause() : caught);
        if (cause instanceof Error) {
            return cause;
        }
        Error taskError = findError(futures);
        return taskError != null ? taskError : cause;
    }

    private static Error findError(List<? extends CompletableFuture<?>> futures) {
        for (CompletableFuture<?> future : futures) {
            if (future.state() == Future.State.FAILED) {
                Throwable thrown = unwrapCompletion(future.exceptionNow());
                if (thrown instanceof Error error) {
                    return error;
                }
            }
        }
        return null;
    }

    private static Throwable unwrapCompletion(Throwable failure) {
        Throwable current = failure;
        while (current instanceof CompletionException wrapped && wrapped.getCause() != null) {
            current = wrapped.getCause();
        }
        return current;
    }

    /**
     * A missing or malformed date is a broken record: it goes the way of any field parse error, so
     * {@code convert} counts it and logs it with the event's file and position in one place.
     */
    private LocalDateTime parseEventDateTime(BracketsNode dateNode) {
        String dateStr = dateNode.asString();
        if (dateStr == null) {
            throw new LogParseException("missing event date");
        }
        try {
            return toUtc(timeZone, LocalDateTime.parse(dateStr, DATE_FORMATTER));
        } catch (DateTimeParseException e) {
            throw new LogParseException("invalid event date '" + dateStr + "'", e);
        }
    }

    private void recordFailure(String fileName) {
        failedConversions.incrementAndGet();
        converterMetrics.recordConversionFailure(fileName);
    }

    private LocalDateTime toUtc(ZoneId zoneId, LocalDateTime dateTime) {
        return dateTime.atZone(zoneId)
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
    }

    /**
     * @apiNote Exposed for tests only — internal counter of items skipped for insufficient fields. Each
     * is also a failed conversion, counted in {@link #getFailedConversions}.
     */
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
