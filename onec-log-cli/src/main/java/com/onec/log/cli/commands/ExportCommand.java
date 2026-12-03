package com.onec.log.cli.commands;

import java.util.Locale;
import tools.jackson.core.JacksonException;
import com.onec.log.cli.config.SmartDefaultProvider;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.core.exception.ReferenceResolutionException;
import com.onec.log.exporter.util.ExceptionUtils;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParseResult;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Component
@Command(name = "export", description = "Exports 1C logs to a specified destination", mixinStandardHelpOptions = true, defaultValueProvider = SmartDefaultProvider.class)
public class ExportCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ExportCommand.class);
    // String constant required by picocli @Option(defaultValue) which only accepts compile-time constants.
    // Runtime check ensures this stays in sync with EventLogExporterSettings.DEFAULT_PORTION.
    static final String DEFAULT_BATCH_SIZE = "1000";
    static final String DEFAULT_WRITE_TIMEOUT = "60";
    static final String DEFAULT_SHUTDOWN_TIMEOUT = "10";
    static final int EXIT_CODE_INTERRUPTED = 130;
    private static final Duration MAX_CLOSE_TIMEOUT_ON_ABORT = Duration.ofSeconds(5);
    private static final long MIN_CLOSE_GRACE_MS = 1000L;

    static {
        if (Integer.parseInt(DEFAULT_BATCH_SIZE) != com.onec.log.core.EventLogExporterSettings.DEFAULT_PORTION) {
            throw new ExceptionInInitializerError("DEFAULT_BATCH_SIZE (" + DEFAULT_BATCH_SIZE
                    + ") must match EventLogExporterSettings.DEFAULT_PORTION ("
                    + com.onec.log.core.EventLogExporterSettings.DEFAULT_PORTION + ")");
        }
    }

    @Spec
    CommandSpec spec;

    @Parameters(index = "0", description = "Path to the source 1C log file (.lgp)")
    private Path sourcePath;

    @Option(names = {"-f", "--format"}, description = "Export format: ${COMPLETION-CANDIDATES} (json=JSON Lines, csv=comma-separated values, log=structured log). Used only for stdout target. Default: ${DEFAULT-VALUE}", defaultValue = "json")
    private ExportFormat format;

    @Option(names = {"-t", "--target"}, description = "Export target: ${COMPLETION-CANDIDATES} (stdout=print to console, others=export to storage). Default: ${DEFAULT-VALUE}", defaultValue = "stdout")
    private ExportTarget target;

    @Option(names = {"--batch-size"}, description = "Batch size for storage export. Default: ${DEFAULT-VALUE}", defaultValue = DEFAULT_BATCH_SIZE)
    private int batchSize;

    @Option(names = {"--write-timeout"}, description = "Write timeout in seconds for storage export. Default: ${DEFAULT-VALUE}", defaultValue = DEFAULT_WRITE_TIMEOUT)
    private int writeTimeout;

    @Option(names = {"--shutdown-timeout"}, description = "Graceful shutdown budget in seconds on Ctrl+C / SIGTERM. Default: ${DEFAULT-VALUE}", defaultValue = DEFAULT_SHUTDOWN_TIMEOUT)
    private int shutdownTimeout;

    // ClickHouse Options
    @Option(names = {"--ch-url"}, description = "ClickHouse connection string (e.g., jdbc:clickhouse://localhost:8123/default)")
    private String clickHouseUrl;

    @Option(names = {"--ch-truststore"}, description = "Path to truststore file for ClickHouse SSL (JKS, PKCS12, or PEM)")
    private String clickHouseTruststore;

    @Option(names = {"--ch-truststore-password"}, description = "Truststore password for ClickHouse SSL", arity = "0..1", interactive = true)
    private String clickHouseTruststorePassword;

    // ElasticSearch Options
    @Option(names = {"--es-hosts"}, description = "ElasticSearch hosts (comma separated, e.g., http://localhost:9200)")
    private String elasticSearchHosts;

    @Option(names = {"--es-index"}, description = "ElasticSearch index name")
    private String elasticSearchIndex;

    @Option(names = {"--es-user"}, description = "ElasticSearch username")
    private String elasticSearchUser;

    @Option(names = {"--es-password"}, description = "ElasticSearch password", arity = "0..1", interactive = true)
    private String elasticSearchPassword;

    @Option(names = {"--es-apikey"}, description = "ElasticSearch API Key", arity = "0..1", interactive = true)
    private String elasticSearchApiKey;

    @Option(names = {"--es-insecure"}, description = "Disable SSL certificate verification for ElasticSearch (insecure, for development only)")
    private boolean elasticSearchInsecure;

    @Option(names = {"--es-truststore"}, description = "Path to truststore file for ElasticSearch SSL (JKS, PKCS12, or PEM)")
    private String elasticSearchTruststore;

    @Option(names = {"--es-truststore-password"}, description = "Truststore password for ElasticSearch SSL", arity = "0..1", interactive = true)
    private String elasticSearchTruststorePassword;

    @Option(names = {"--es-deterministic-ids"},
            description = "Use deterministic document _id derived from (fileName, endPosition) for exactly-once dedup on retry. "
                    // "%%" — picocli runs descriptions through String.format, so a literal percent
                    // must be escaped; otherwise "% h" is parsed as a format specifier, formatting
                    // fails and the whole description is printed raw, with "%n" left unresolved.
                    + "Default: false (auto-generated _id, ~10-20%% higher throughput, may produce duplicates only on the in-flight retried batch).")
    private boolean elasticSearchDeterministicIds;

    @Option(names = {"--es-refresh-interval"},
            description = "Index refresh_interval applied to the ElasticSearch index template (newly created indices only). "
                    + "Format: ES time units (30s, 1m) or -1 to disable. Default: 30s.")
    private String elasticSearchRefreshInterval;

    // OpenSearch Options
    @Option(names = {"--os-hosts"}, description = "OpenSearch hosts (comma separated, e.g., https://localhost:9200)")
    private String openSearchHosts;

    @Option(names = {"--os-index"}, description = "OpenSearch index name")
    private String openSearchIndex;

    @Option(names = {"--os-user"}, description = "OpenSearch username")
    private String openSearchUser;

    @Option(names = {"--os-password"}, description = "OpenSearch password", arity = "0..1", interactive = true)
    private String openSearchPassword;

    @Option(names = {"--os-apikey"}, description = "OpenSearch API Key (format: id:key or just key)", arity = "0..1", interactive = true)
    private String openSearchApiKey;

    @Option(names = {"--os-insecure"}, description = "Disable SSL certificate verification for OpenSearch (insecure, for development only)")
    private boolean openSearchInsecure;

    @Option(names = {"--os-truststore"}, description = "Path to truststore file for OpenSearch SSL (JKS, PKCS12, or PEM)")
    private String openSearchTruststore;

    @Option(names = {"--os-truststore-password"}, description = "Truststore password for OpenSearch SSL", arity = "0..1", interactive = true)
    private String openSearchTruststorePassword;

    @Option(names = {"--os-deterministic-ids"},
            description = "Use deterministic document _id derived from (fileName, endPosition) for exactly-once dedup on retry. "
                    // "%%" — picocli runs descriptions through String.format, so a literal percent
                    // must be escaped; otherwise "% h" is parsed as a format specifier, formatting
                    // fails and the whole description is printed raw, with "%n" left unresolved.
                    + "Default: false (auto-generated _id, ~10-20%% higher throughput, may produce duplicates only on the in-flight retried batch).")
    private boolean openSearchDeterministicIds;

    @Option(names = {"--os-refresh-interval"},
            description = "Index refresh_interval applied to the OpenSearch index template (newly created indices only). "
                    + "Format: OS time units (30s, 1m) or -1 to disable. Default: 30s.")
    private String openSearchRefreshInterval;

    // Logstash Options
    @Option(names = {"--ls-hosts"}, description = "Logstash TCP input hosts (comma separated, e.g., localhost:5044)")
    private String logstashHosts;

    @Option(names = {"--ls-index"}, description = "Logstash index name prefix")
    private String logstashIndex;

    @Option(names = {"--ls-insecure"}, description = "Disable SSL certificate verification for Logstash (insecure, for development only)")
    private boolean logstashInsecure;

    @Option(names = {"--ls-truststore"}, description = "Path to truststore file for Logstash SSL (JKS, PKCS12, or PEM); enables TLS automatically")
    private String logstashTruststore;

    @Option(names = {"--ls-truststore-password"}, description = "Truststore password for Logstash SSL", arity = "0..1", interactive = true)
    private String logstashTruststorePassword;

    @Option(names = {"--ls-cursor-file"}, description = "Cursor file path for Logstash (default: .logstash-cursor in current directory)")
    private Path logstashCursorFile;

    // Loki Options
    @Option(names = {"--loki-url"}, description = "Loki Push API URL (e.g., http://localhost:3100)")
    private String lokiUrl;

    @Option(names = {"--loki-user"}, description = "Loki username (HTTP Basic auth)")
    private String lokiUser;

    @Option(names = {"--loki-password"}, description = "Loki password", arity = "0..1", interactive = true)
    private String lokiPassword;

    @Option(names = {"--loki-bearer-token"}, description = "Loki Bearer token (e.g., Grafana Cloud API key)", arity = "0..1", interactive = true)
    private String lokiBearerToken;

    @Option(names = {"--loki-tenant-id"}, description = "Loki tenant ID (X-Scope-OrgID header)")
    private String lokiTenantId;

    @Option(names = {"--loki-insecure"}, description = "Disable SSL certificate verification for Loki")
    private boolean lokiInsecure;

    @Option(names = {"--loki-truststore"}, description = "Path to truststore file for Loki SSL (JKS, PKCS12, or PEM)")
    private String lokiTruststore;

    @Option(names = {"--loki-truststore-password"}, description = "Truststore password for Loki SSL", arity = "0..1", interactive = true)
    private String lokiTruststorePassword;

    @Option(names = {"--loki-cursor-file"}, description = "Cursor file path for Loki (default: .loki-cursor in current directory)")
    private Path lokiCursorFile;

    @Option(names = {"--loki-protobuf"}, description = "Use Protobuf + Snappy format instead of JSON + GZIP for Loki Push API")
    private boolean lokiProtobuf;

    // Alloy Options
    @Option(names = {"--alloy-url"}, description = "Alloy OTLP HTTP URL (e.g., http://localhost:4318)")
    private String alloyUrl;

    @Option(names = {"--alloy-user"}, description = "Alloy username (HTTP Basic auth)")
    private String alloyUser;

    @Option(names = {"--alloy-password"}, description = "Alloy password", arity = "0..1", interactive = true)
    private String alloyPassword;

    @Option(names = {"--alloy-bearer-token"}, description = "Alloy Bearer token", arity = "0..1", interactive = true)
    private String alloyBearerToken;

    @Option(names = {"--alloy-insecure"}, description = "Disable SSL certificate verification for Alloy")
    private boolean alloyInsecure;

    @Option(names = {"--alloy-truststore"}, description = "Path to truststore file for Alloy SSL (JKS, PKCS12, or PEM)")
    private String alloyTruststore;

    @Option(names = {"--alloy-truststore-password"}, description = "Truststore password for Alloy SSL", arity = "0..1", interactive = true)
    private String alloyTruststorePassword;

    @Option(names = {"--alloy-cursor-file"}, description = "Cursor file path for Alloy (default: .alloy-cursor in current directory)")
    private Path alloyCursorFile;

    // VictoriaLogs Options
    @Option(names = {"--vl-url"}, description = "VictoriaLogs URL (e.g., http://localhost:9428)")
    private String victoriaLogsUrl;

    @Option(names = {"--vl-user"}, description = "VictoriaLogs username (HTTP Basic auth)")
    private String victoriaLogsUser;

    @Option(names = {"--vl-password"}, description = "VictoriaLogs password", arity = "0..1", interactive = true)
    private String victoriaLogsPassword;

    @Option(names = {"--vl-bearer-token"}, description = "VictoriaLogs Bearer token", arity = "0..1", interactive = true)
    private String victoriaLogsBearerToken;

    @Option(names = {"--vl-account-id"}, description = "VictoriaLogs AccountID header")
    private String victoriaLogsAccountId;

    @Option(names = {"--vl-project-id"}, description = "VictoriaLogs ProjectID header")
    private String victoriaLogsProjectId;

    @Option(names = {"--vl-insecure"}, description = "Disable SSL certificate verification for VictoriaLogs")
    private boolean victoriaLogsInsecure;

    @Option(names = {"--vl-truststore"}, description = "Path to truststore file for VictoriaLogs SSL (JKS, PKCS12, or PEM)")
    private String victoriaLogsTruststore;

    @Option(names = {"--vl-truststore-password"}, description = "Truststore password for VictoriaLogs SSL", arity = "0..1", interactive = true)
    private String victoriaLogsTruststorePassword;

    @Option(names = {"--vl-cursor-file"}, description = "Cursor file path for VictoriaLogs (default: .victorialogs-cursor in current directory)")
    private Path victoriaLogsCursorFile;

    @Option(names = {"--vl-gzip"}, description = "GZIP compression for VictoriaLogs. Disable with --vl-gzip=false (or --vl-gzip false). Default: ${DEFAULT-VALUE}",
            arity = "0..1", fallbackValue = "true", defaultValue = "true")
    private boolean victoriaLogsGzip;

    @Option(names = {"--vl-msg-field"}, description = "VictoriaLogs _msg_field query parameter")
    private String victoriaLogsMsgField;

    @Option(names = {"--vl-time-field"}, description = "VictoriaLogs _time_field query parameter")
    private String victoriaLogsTimeField;

    @Option(names = {"--vl-stream-fields"}, description = "VictoriaLogs _stream_fields query parameter (comma-separated)")
    private String victoriaLogsStreamFields;

    @Override
    public Integer call() {
        String secretProblem = findSecretProblem();
        if (secretProblem != null) {
            printError(secretProblem);
            return 1;
        }

        if (shutdownTimeout <= 0) {
            printError("Error: --shutdown-timeout must be a positive integer, got: " + shutdownTimeout);
            return 1;
        }

        if (!sourcePath.toString().toLowerCase(Locale.ROOT).endsWith(".lgp")) {
            printError("Error: Source file must have .lgp extension: " + sourcePath);
            return 1;
        }

        if (!Files.exists(sourcePath)) {
            printError("Error: Source file does not exist: " + sourcePath);
            return 1;
        }

        Path lgfPath = findLgfFile(sourcePath);
        if (lgfPath == null || !Files.exists(lgfPath)) {
            printError("Error: Global log format file (1Cv8.lgf) not found in the directory of the source file.");
            return 1;
        }

        CliShutdownCoordinator shutdown = createShutdownCoordinator(resolveShutdownTimeout());
        Thread shutdownHook = registerShutdownHook(shutdown);
        try (LgfReader lgfReader = createLgfReader(lgfPath.toString());
             LgpReader lgpReader = createLgpReader(sourcePath.toString(), lgfReader)) {

            if (target == ExportTarget.stdout) {
                return exportToStdout(lgpReader, shutdown);
            } else {
                return exportToStorage(lgpReader, shutdown);
            }

        } catch (ExportCommandException e) {
            printError(e.getMessage());
            if (e.getCause() != null) {
                logger.debug("Root cause:", e);
            }
            return 1;
        } catch (LogFileNotFoundException | LogParseException | ReferenceResolutionException e) {
            logger.error("Error parsing log file: {}", e.getMessage(), e);
            return 1;
        } catch (Exception e) {
            logger.error("An unexpected error occurred: {}", e.getMessage(), e);
            return 2;
        } finally {
            shutdown.markCompleted();
            unregisterShutdownHook(shutdownHook);
        }
    }

    private Integer exportToStdout(LgpReader lgpReader, CliShutdownCoordinator shutdown) throws JacksonException {
        var out = spec.commandLine().getOut();
        CancellationToken token = shutdown.cancellationToken();
        try {
            if (format == ExportFormat.csv) {
                out.println(OutputFormatter.CSV_HEADER);
            }

            EventLogItem item;
            while (!shutdown.isStopRequested() && (item = lgpReader.readNextEventLogItem(token)) != null) {
                String line = switch (format) {
                    case json -> OutputFormatter.toJson(item);
                    case csv -> OutputFormatter.toCsv(item);
                    case log -> OutputFormatter.toLog(item);
                };
                out.println(line);
            }
        } finally {
            out.flush();
        }
        if (shutdown.isStopRequested()) {
            printError("Export interrupted; flushed partial output to stdout.");
            return EXIT_CODE_INTERRUPTED;
        }
        return 0;
    }

    private enum WriteOutcome {
        COMPLETED,
        ABORTED_ON_SHUTDOWN
    }

    private Integer exportToStorage(LgpReader lgpReader, CliShutdownCoordinator shutdown) {
        if (batchSize <= 0) {
            printError("Error: --batch-size must be a positive integer, got: " + batchSize);
            return 1;
        }
        if (writeTimeout <= 0) {
            printError("Error: --write-timeout must be a positive integer, got: " + writeTimeout);
            return 1;
        }

        Duration writeBudget = resolveWriteTimeout();
        CancellationToken token = shutdown.cancellationToken();
        EventLogWriter writer = null;
        boolean aborted = false;
        boolean inFlightAbortedOnShutdown = false;

        try {
            writer = createWriter();
            List<EventLogItem> batch = new ArrayList<>();
            EventLogItem item;

            while (!shutdown.isStopRequested() && (item = lgpReader.readNextEventLogItem(token)) != null) {
                batch.add(item);
                if (batch.size() >= batchSize) {
                    WriteOutcome outcome = writeBatch(writer, List.copyOf(batch), writeBudget, shutdown);
                    batch.clear();
                    if (outcome == WriteOutcome.ABORTED_ON_SHUTDOWN) {
                        inFlightAbortedOnShutdown = true;
                        break;
                    }
                }
            }

            if (!shutdown.isStopRequested() && !batch.isEmpty()) {
                WriteOutcome outcome = writeBatch(writer, List.copyOf(batch), writeBudget, shutdown);
                batch.clear();
                if (outcome == WriteOutcome.ABORTED_ON_SHUTDOWN) {
                    inFlightAbortedOnShutdown = true;
                }
            }

            if (shutdown.isStopRequested()) {
                aborted = true;
                if (!batch.isEmpty()) {
                    flushRemainingOnShutdown(writer, List.copyOf(batch), writeBudget, shutdown);
                    batch.clear();
                } else if (!inFlightAbortedOnShutdown) {
                    printError("Export interrupted; buffered data flushed, closing storage.");
                }
                return EXIT_CODE_INTERRUPTED;
            }

            logger.info("Export completed successfully.");
            return 0;
        } catch (CompletionException e) {
            aborted = true;
            throw unwrapCompletionException(e);
        } catch (LogParseException | LogFileNotFoundException | ReferenceResolutionException
                 | ExportCommandException e) {
            aborted = true;
            throw e;
        } catch (Exception e) {
            aborted = true;
            throw new ExportCommandException("Export to storage failed", e);
        } finally {
            if (writer != null) {
                closeWriter(writer, shutdown, aborted || shutdown.isStopRequested());
            }
        }
    }

    /**
     * Runs {@link EventLogWriter#writeEventLogDataAsync} off the caller thread so that both
     * {@code --write-timeout} and a shutdown signal bound blocking writers (HTTP/ES/OS/Logstash
     * perform connection setup and retries synchronously inside {@code writeEventLogDataAsync})
     * as well as async writers (ClickHouse), and actively cancel the underlying future and
     * interrupt the worker thread on timeout (GitLab #67).
     */
    private WriteOutcome writeBatch(EventLogWriter writer, List<EventLogItem> batch,
                                    Duration writeBudget, CliShutdownCoordinator shutdown) {
        InFlightWrite inFlight = startWrite(writer, batch);
        long writeDeadlineNanos = System.nanoTime() + writeBudget.toNanos();
        CompletableFuture<Void> stopSignal = new CompletableFuture<>();
        shutdown.setOnStopListener(() -> stopSignal.complete(null));
        try {
            CompletableFuture.anyOf(inFlight.outcome(), stopSignal)
                    .get(writeBudget.toNanos(), TimeUnit.NANOSECONDS);

            if (!inFlight.outcome().isDone()) {
                // Shutdown signal arrived while the batch was in flight: switch to the remaining
                // shutdown budget (capped by the original write deadline).
                long remainingWriteNanos = Math.max(0L, writeDeadlineNanos - System.nanoTime());
                long remainingShutdownNanos = shutdown.remainingBudget().toNanos();
                long waitNanos = Math.min(remainingWriteNanos, remainingShutdownNanos);
                if (waitNanos <= 0L) {
                    inFlight.cancel();
                    printError("Export interrupted: in-flight write of " + batch.size()
                            + " event(s) did not complete within shutdown timeout and was cancelled;"
                            + " backend delivery status of the last batch is unknown.");
                    return WriteOutcome.ABORTED_ON_SHUTDOWN;
                }
                try {
                    inFlight.outcome().get(waitNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException _) {
                    inFlight.cancel();
                    printError("Export interrupted: in-flight write of " + batch.size()
                            + " event(s) did not complete within shutdown timeout ("
                            + CliShutdownCoordinator.formatDuration(shutdown.shutdownTimeout())
                            + ") and was cancelled; backend delivery status of the last batch is unknown.");
                    return WriteOutcome.ABORTED_ON_SHUTDOWN;
                }
            } else {
                // Propagate completion error if outcome completed exceptionally.
                inFlight.outcome().get();
            }
            return WriteOutcome.COMPLETED;
        } catch (TimeoutException e) {
            inFlight.cancel();
            throw new ExportCommandException(
                    "Export to storage timed out after " + CliShutdownCoordinator.formatDuration(writeBudget)
                            + "; in-flight write was cancelled, backend delivery status of the last batch is unknown",
                    e);
        } catch (ExecutionException e) {
            throw propagateExecutionCause(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            inFlight.cancel();
            if (shutdown.isStopRequested()) {
                printError("Export interrupted while waiting for in-flight write of " + batch.size()
                        + " event(s); write cancelled, backend delivery status is unknown.");
                return WriteOutcome.ABORTED_ON_SHUTDOWN;
            }
            throw new ExportCommandException("Export to storage interrupted", e);
        } finally {
            shutdown.clearOnStopListener();
        }
    }

    private void flushRemainingOnShutdown(EventLogWriter writer, List<EventLogItem> batch,
                                          Duration writeBudget, CliShutdownCoordinator shutdown) {
        Duration remaining = shutdown.remainingBudget();
        if (remaining.isZero() || remaining.isNegative()) {
            printError("Export interrupted; shutdown timeout exhausted, " + batch.size()
                    + " buffered event(s) were not flushed.");
            return;
        }
        Duration flushBudget = remaining.compareTo(writeBudget) < 0 ? remaining : writeBudget;
        InFlightWrite inFlight = startWrite(writer, batch);
        try {
            inFlight.outcome().get(flushBudget.toNanos(), TimeUnit.NANOSECONDS);
            printError("Export interrupted; flushed " + batch.size() + " buffered event(s) before exit.");
        } catch (TimeoutException _) {
            inFlight.cancel();
            printError("Export interrupted; flushing " + batch.size()
                    + " buffered event(s) timed out within shutdown budget ("
                    + CliShutdownCoordinator.formatDuration(flushBudget)
                    + ") and was cancelled; backend delivery status is unknown.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error err) {
                throw err;
            }
            String reason = cause != null && cause.getMessage() != null ? cause.getMessage() : String.valueOf(cause);
            logger.warn("Failed to flush {} buffered event(s) on shutdown: {}", batch.size(), reason, cause);
            printError("Export interrupted; failed to flush " + batch.size()
                    + " buffered event(s): " + reason);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            inFlight.cancel();
            printError("Export interrupted while flushing " + batch.size()
                    + " buffered event(s); delivery status is unknown.");
        }
    }

    private static InFlightWrite startWrite(EventLogWriter writer, List<EventLogItem> batch) {
        AtomicReference<CompletableFuture<Void>> writeFutureRef = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CompletableFuture<Void> outcome = new CompletableFuture<>();
        Thread worker = Thread.ofVirtual().name("cli-export-write").start(() -> {
            try {
                CompletableFuture<Void> wf = writer.writeEventLogDataAsync(batch);
                if (wf == null) {
                    outcome.complete(null);
                    return;
                }
                writeFutureRef.set(wf);
                if (cancelled.get()) {
                    wf.cancel(true);
                    return;
                }
                wf.whenComplete((_, ex) -> {
                    if (ex != null) {
                        outcome.completeExceptionally(ex);
                    } else {
                        outcome.complete(null);
                    }
                });
            } catch (Throwable t) { // NOSONAR java:S1181 — Errors must surface to caller rather than hanging outcome
                outcome.completeExceptionally(t);
            }
        });
        return new InFlightWrite(outcome, writeFutureRef, cancelled, worker);
    }

    private record InFlightWrite(
            CompletableFuture<Void> outcome,
            AtomicReference<CompletableFuture<Void>> writeFutureRef,
            AtomicBoolean cancelled,
            Thread worker) {

        void cancel() {
            cancelled.set(true);
            CompletableFuture<Void> wf = writeFutureRef.get();
            if (wf != null) {
                wf.cancel(true);
            }
            worker.interrupt();
        }
    }

    private static RuntimeException propagateExecutionCause(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof Error err) {
            throw err;
        }
        if (cause instanceof CompletionException ce) {
            return ce;
        }
        return new CompletionException(cause);
    }

    private void closeWriter(EventLogWriter writer, CliShutdownCoordinator shutdown, boolean bounded) {
        if (!bounded) {
            try {
                writer.close();
            } catch (Exception e) {
                throw new ExportCommandException("Export to storage failed", e);
            }
            return;
        }

        Duration closeBudget = resolveCloseBudget(shutdown);
        CompletableFuture<Void> closeFuture = new CompletableFuture<>();
        Thread closer = Thread.ofVirtual().name("cli-export-close").start(() -> {
            try {
                writer.close();
                closeFuture.complete(null);
            } catch (Throwable t) { // NOSONAR java:S1181 — propagate close failures back to caller
                closeFuture.completeExceptionally(t);
            }
        });

        try {
            closeFuture.get(closeBudget.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            closer.interrupt();
            String message = "Storage writer did not finish closing within "
                    + CliShutdownCoordinator.formatDuration(closeBudget)
                    + "; cursor finalization or connection cleanup may be incomplete.";
            logger.warn(message);
            printError(message);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error err) {
                throw err;
            }
            logger.warn("Error closing storage writer: {}",
                    cause != null ? cause.getMessage() : e.getMessage(), cause);
            printError("Warning: failed to close storage writer cleanly: "
                    + (cause != null ? cause.getMessage() : e.getMessage()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            closer.interrupt();
            printError("Interrupted while closing storage writer; cursor finalization may be incomplete.");
        }
    }

    private static Duration resolveCloseBudget(CliShutdownCoordinator shutdown) {
        Duration minGrace = Duration.ofMillis(Math.min(MIN_CLOSE_GRACE_MS, shutdown.shutdownTimeout().toMillis()));
        if (shutdown.isStopRequested()) {
            Duration remaining = shutdown.remainingBudget();
            return remaining.compareTo(minGrace) > 0 ? remaining : minGrace;
        }
        return shutdown.shutdownTimeout().compareTo(MAX_CLOSE_TIMEOUT_ON_ABORT) < 0
                ? shutdown.shutdownTimeout()
                : MAX_CLOSE_TIMEOUT_ON_ABORT;
    }

    protected Duration resolveWriteTimeout() {
        return Duration.ofSeconds(writeTimeout);
    }

    protected Duration resolveShutdownTimeout() {
        return Duration.ofSeconds(shutdownTimeout);
    }

    protected CliShutdownCoordinator createShutdownCoordinator(Duration budget) {
        return new CliShutdownCoordinator(budget, this::printError);
    }

    protected Thread registerShutdownHook(CliShutdownCoordinator coordinator) {
        Thread hook = coordinator.newHookThread();
        Runtime.getRuntime().addShutdownHook(hook);
        return hook;
    }

    protected void unregisterShutdownHook(Thread hook) {
        if (hook == null) {
            return;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException _) {
            // JVM shutdown is already in progress (this hook is executing).
        }
    }

    // Package-private so the unwrapping can be pinned without running an export.
    static RuntimeException unwrapCompletionException(CompletionException e) {
        Throwable cause = null;
        for (Throwable t : ExceptionUtils.causeChain(e.getCause())) {
            if (!(t instanceof CompletionException)) {
                cause = t;
                break;
            }
        }
        if (cause instanceof TimeoutException) {
            return new ExportCommandException("Export to storage timed out", cause);
        }
        if (cause instanceof LogParseException || cause instanceof LogFileNotFoundException) {
            return (RuntimeException) cause;
        }
        if (cause instanceof ExportCommandException ece) {
            return ece;
        }
        return new ExportCommandException("Export to storage failed", cause != null ? cause : e);
    }

    protected EventLogWriter createWriter() {
        return switch (target) {
            case clickhouse -> StorageWriterFactory.createClickHouseWriter(
                    clickHouseUrl, clickHouseTruststore, clickHouseTruststorePassword);
            case elasticsearch -> StorageWriterFactory.createElasticSearchWriter(
                    elasticSearchHosts, elasticSearchIndex, elasticSearchApiKey,
                    elasticSearchUser, elasticSearchPassword,
                    new SslOptions(elasticSearchInsecure, elasticSearchTruststore, elasticSearchTruststorePassword),
                    elasticSearchDeterministicIds, elasticSearchRefreshInterval);
            case opensearch -> StorageWriterFactory.createOpenSearchWriter(
                    openSearchHosts, openSearchIndex, openSearchApiKey,
                    openSearchUser, openSearchPassword,
                    new SslOptions(openSearchInsecure, openSearchTruststore, openSearchTruststorePassword),
                    openSearchDeterministicIds, openSearchRefreshInterval);
            case logstash -> StorageWriterFactory.createLogstashWriter(
                    logstashHosts, logstashIndex,
                    new SslOptions(logstashInsecure, logstashTruststore, logstashTruststorePassword),
                    logstashCursorFile);
            case loki -> StorageWriterFactory.createLokiWriter(
                    lokiUrl, lokiBearerToken, lokiUser, lokiPassword,
                    lokiTenantId,
                    new SslOptions(lokiInsecure, lokiTruststore, lokiTruststorePassword),
                    lokiCursorFile, lokiProtobuf);
            case alloy -> StorageWriterFactory.createAlloyWriter(
                    alloyUrl, alloyBearerToken, alloyUser, alloyPassword,
                    new SslOptions(alloyInsecure, alloyTruststore, alloyTruststorePassword),
                    alloyCursorFile);
            case victorialogs -> StorageWriterFactory.createVictoriaLogsWriter(
                    new VictoriaLogsWriterParams(
                            victoriaLogsUrl, victoriaLogsBearerToken, victoriaLogsUser, victoriaLogsPassword,
                            victoriaLogsAccountId, victoriaLogsProjectId,
                            new SslOptions(victoriaLogsInsecure, victoriaLogsTruststore, victoriaLogsTruststorePassword),
                            victoriaLogsCursorFile,
                            victoriaLogsGzip, victoriaLogsMsgField, victoriaLogsTimeField, victoriaLogsStreamFields));
            case stdout -> throw new IllegalStateException("stdout target should not use createWriter");
        };
    }

    // --- Readers ---

    /**
     * One-shot CLI export deliberately keeps {@link LgfReader}'s default cache limits
     * ({@value LgfReader#DEFAULT_CACHE_MAX_SIZE} entries per cache, 1h TTL; see #158).
     */
    protected LgfReader createLgfReader(String path) {
        return new LgfReader(path);
    }

    protected LgpReader createLgpReader(String path, LgfReader lgfReader) {
        return new LgpReader(new LgpReaderConfig(path, ZoneId.systemDefault(), lgfReader, LocalDateTime.MIN));
    }

    // --- Utilities ---

    private Path findLgfFile(Path lgpPath) {
        Path parent = lgpPath.toAbsolutePath().getParent();
        if (parent == null) return null;
        return parent.resolve("1Cv8.lgf");
    }

    /**
     * Writes an operator-facing error to stderr.
     *
     * <p>Only to stderr. It used to also call {@code logger.error}, which duplicated every message —
     * and with the default Spring Boot console appender the copy went to stdout, i.e. into the data
     * channel a caller pipes into {@code jq}.
     */
    private void printError(String message) {
        spec.commandLine().getErr().println(message);
    }

    /**
     * Rejects the two ways a secret option can go wrong on the command line.
     *
     * <p>The first is a secret with {@code --target stdout}. No stdout export needs a credential, and
     * a bare interactive option prints its prompt to stdout — picocli writes it there directly, and
     * {@code CommandLine#setOut} does not redirect it — so the prompt lands in the JSON stream. The
     * documentation could only ask callers not to do this; one comparison makes it impossible.
     *
     * <p>The second is a secret given without a value where nothing could supply one.
     *
     * <p>An {@code interactive} option asks for its value on the console when it is given bare. With
     * no terminal — CI, cron, {@code < /dev/null} — picocli reads end-of-stream and binds an empty
     * string, and the export then proceeds with an empty password: previously the same command line
     * failed at parse time with "Missing required parameter", so the change would have traded a clear
     * error for a 401 from the backend. An empty value is never a legitimate credential, so it is
     * rejected here whatever produced it (including a bare Enter at a real prompt).
     *
     * @return the operator-facing message, or {@code null} if every secret that was given has a value
     */
    private String findSecretProblem() {
        ParseResult parseResult = spec.commandLine().getParseResult();
        if (parseResult == null) {
            // The command was invoked without going through picocli's parser (direct call()).
            return null;
        }
        for (OptionSpec option : parseResult.matchedOptions()) {
            if (!option.interactive()) {
                continue;
            }
            String name = option.longestName();
            if (target == ExportTarget.stdout) {
                return "Error: " + name + " cannot be combined with --target stdout."
                        + " stdout carries the exported data, and picocli writes the prompt for an"
                        + " interactive option there — the two would end up interleaved.";
            }
            if (isEmptySecret(option.getValue())) {
                return "Error: " + name + " was given without a value and none could be read"
                        + " (interactive input needs a terminal). Pass " + name + "=<value>"
                        + ", or leave the option out and set the matching ONEC_LOG_* environment variable.";
            }
        }
        return null;
    }

    /**
     * Both shapes a secret option can bind to.
     *
     * <p>{@code char[]} is not used by any option today, and handling it is not speculation: moving
     * the secrets off {@code String} is a queued change, and matching on {@code String} alone would
     * make this guard silently stop matching the day it lands — without a single test turning red,
     * because every test goes through the same field.
     */
    static boolean isEmptySecret(Object value) {
        if (value instanceof String s) {
            return s.isEmpty();
        }
        return value instanceof char[] chars && chars.length == 0;
    }
}
