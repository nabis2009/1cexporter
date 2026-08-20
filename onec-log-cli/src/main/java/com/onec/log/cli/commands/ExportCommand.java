package com.onec.log.cli.commands;

import tools.jackson.core.JacksonException;
import com.onec.log.cli.config.SmartDefaultProvider;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.core.exception.LogFileNotFoundException;
import com.onec.log.core.exception.LogParseException;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.parser.reader.LgpReaderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@Command(name = "export", description = "Exports 1C logs to a specified destination", mixinStandardHelpOptions = true, defaultValueProvider = SmartDefaultProvider.class)
public class ExportCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ExportCommand.class);
    // String constant required by picocli @Option(defaultValue) which only accepts compile-time constants.
    // Runtime check ensures this stays in sync with EventLogExporterSettings.DEFAULT_PORTION.
    static final String DEFAULT_BATCH_SIZE = "1000";
    static final String DEFAULT_WRITE_TIMEOUT = "60";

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

    // ClickHouse Options
    @Option(names = {"--ch-url"}, description = "ClickHouse connection string (e.g., jdbc:clickhouse://localhost:8123/default)")
    private String clickHouseUrl;

    @Option(names = {"--ch-truststore"}, description = "Path to truststore file for ClickHouse SSL (JKS, PKCS12, or PEM)")
    private String clickHouseTruststore;

    @Option(names = {"--ch-truststore-password"}, description = "Truststore password for ClickHouse SSL")
    private String clickHouseTruststorePassword;

    // ElasticSearch Options
    @Option(names = {"--es-hosts"}, description = "ElasticSearch hosts (comma separated, e.g., http://localhost:9200)")
    private String elasticSearchHosts;

    @Option(names = {"--es-index"}, description = "ElasticSearch index name")
    private String elasticSearchIndex;

    @Option(names = {"--es-user"}, description = "ElasticSearch username")
    private String elasticSearchUser;

    @Option(names = {"--es-password"}, description = "ElasticSearch password")
    private String elasticSearchPassword;

    @Option(names = {"--es-apikey"}, description = "ElasticSearch API Key")
    private String elasticSearchApiKey;

    @Option(names = {"--es-insecure"}, description = "Disable SSL certificate verification for ElasticSearch (insecure, for development only)")
    private boolean elasticSearchInsecure;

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

    @Option(names = {"--os-password"}, description = "OpenSearch password")
    private String openSearchPassword;

    @Option(names = {"--os-apikey"}, description = "OpenSearch API Key (format: id:key or just key)")
    private String openSearchApiKey;

    @Option(names = {"--os-insecure"}, description = "Disable SSL certificate verification for OpenSearch (insecure, for development only)")
    private boolean openSearchInsecure;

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

    @Option(names = {"--ls-cursor-file"}, description = "Cursor file path for Logstash (default: .logstash-cursor in current directory)")
    private Path logstashCursorFile;

    // Loki Options
    @Option(names = {"--loki-url"}, description = "Loki Push API URL (e.g., http://localhost:3100)")
    private String lokiUrl;

    @Option(names = {"--loki-user"}, description = "Loki username (HTTP Basic auth)")
    private String lokiUser;

    @Option(names = {"--loki-password"}, description = "Loki password")
    private String lokiPassword;

    @Option(names = {"--loki-bearer-token"}, description = "Loki Bearer token (e.g., Grafana Cloud API key)")
    private String lokiBearerToken;

    @Option(names = {"--loki-tenant-id"}, description = "Loki tenant ID (X-Scope-OrgID header)")
    private String lokiTenantId;

    @Option(names = {"--loki-insecure"}, description = "Disable SSL certificate verification for Loki")
    private boolean lokiInsecure;

    @Option(names = {"--loki-cursor-file"}, description = "Cursor file path for Loki (default: .loki-cursor in current directory)")
    private Path lokiCursorFile;

    @Option(names = {"--loki-protobuf"}, description = "Use Protobuf + Snappy format instead of JSON + GZIP for Loki Push API")
    private boolean lokiProtobuf;

    // Alloy Options
    @Option(names = {"--alloy-url"}, description = "Alloy OTLP HTTP URL (e.g., http://localhost:4318)")
    private String alloyUrl;

    @Option(names = {"--alloy-user"}, description = "Alloy username (HTTP Basic auth)")
    private String alloyUser;

    @Option(names = {"--alloy-password"}, description = "Alloy password")
    private String alloyPassword;

    @Option(names = {"--alloy-bearer-token"}, description = "Alloy Bearer token")
    private String alloyBearerToken;

    @Option(names = {"--alloy-insecure"}, description = "Disable SSL certificate verification for Alloy")
    private boolean alloyInsecure;

    @Option(names = {"--alloy-cursor-file"}, description = "Cursor file path for Alloy (default: .alloy-cursor in current directory)")
    private Path alloyCursorFile;

    // VictoriaLogs Options
    @Option(names = {"--vl-url"}, description = "VictoriaLogs URL (e.g., http://localhost:9428)")
    private String victoriaLogsUrl;

    @Option(names = {"--vl-user"}, description = "VictoriaLogs username (HTTP Basic auth)")
    private String victoriaLogsUser;

    @Option(names = {"--vl-password"}, description = "VictoriaLogs password")
    private String victoriaLogsPassword;

    @Option(names = {"--vl-bearer-token"}, description = "VictoriaLogs Bearer token")
    private String victoriaLogsBearerToken;

    @Option(names = {"--vl-account-id"}, description = "VictoriaLogs AccountID header")
    private String victoriaLogsAccountId;

    @Option(names = {"--vl-project-id"}, description = "VictoriaLogs ProjectID header")
    private String victoriaLogsProjectId;

    @Option(names = {"--vl-insecure"}, description = "Disable SSL certificate verification for VictoriaLogs")
    private boolean victoriaLogsInsecure;

    @Option(names = {"--vl-cursor-file"}, description = "Cursor file path for VictoriaLogs (default: .victorialogs-cursor in current directory)")
    private Path victoriaLogsCursorFile;

    @Option(names = {"--vl-gzip"}, description = "Enable GZIP compression for VictoriaLogs (default: true)", defaultValue = "true")
    private boolean victoriaLogsGzip;

    @Option(names = {"--vl-msg-field"}, description = "VictoriaLogs _msg_field query parameter")
    private String victoriaLogsMsgField;

    @Option(names = {"--vl-time-field"}, description = "VictoriaLogs _time_field query parameter")
    private String victoriaLogsTimeField;

    @Option(names = {"--vl-stream-fields"}, description = "VictoriaLogs _stream_fields query parameter (comma-separated)")
    private String victoriaLogsStreamFields;

    @Override
    public Integer call() {
        if (!sourcePath.toString().toLowerCase().endsWith(".lgp")) {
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

        try (LgfReader lgfReader = createLgfReader(lgfPath.toString());
             LgpReader lgpReader = createLgpReader(sourcePath.toString(), lgfReader)) {

            if (target == ExportTarget.stdout) {
                return exportToStdout(lgpReader);
            } else {
                return exportToStorage(lgpReader);
            }

        } catch (ExportCommandException e) {
            printError(e.getMessage());
            if (e.getCause() != null) {
                logger.debug("Root cause:", e);
            }
            return 1;
        } catch (LogFileNotFoundException | LogParseException e) {
            logger.error("Error parsing log file: {}", e.getMessage(), e);
            return 1;
        } catch (Exception e) {
            logger.error("An unexpected error occurred: {}", e.getMessage(), e);
            return 2;
        }
    }

    private Integer exportToStdout(LgpReader lgpReader) throws JacksonException {
        var out = spec.commandLine().getOut();
        if (format == ExportFormat.csv) {
            out.println(OutputFormatter.CSV_HEADER);
        }

        EventLogItem item;
        while ((item = lgpReader.readNextEventLogItem(CancellationToken.NONE)) != null) {
            String line = switch (format) {
                case json -> OutputFormatter.toJson(item);
                case csv -> OutputFormatter.toCsv(item);
                case log -> OutputFormatter.toLog(item);
            };
            out.println(line);
        }
        out.flush();
        return 0;
    }

    private Integer exportToStorage(LgpReader lgpReader) {
        if (batchSize <= 0) {
            printError("Error: --batch-size must be a positive integer, got: " + batchSize);
            return 1;
        }
        if (writeTimeout <= 0) {
            printError("Error: --write-timeout must be a positive integer, got: " + writeTimeout);
            return 1;
        }

        try (EventLogWriter writer = createWriter()) {
            List<EventLogItem> batch = new ArrayList<>();
            EventLogItem item;

            while ((item = lgpReader.readNextEventLogItem(CancellationToken.NONE)) != null) {
                batch.add(item);
                if (batch.size() >= batchSize) {
                    writer.writeEventLogDataAsync(List.copyOf(batch))
                            .orTimeout(writeTimeout, TimeUnit.SECONDS)
                            .join();
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                writer.writeEventLogDataAsync(List.copyOf(batch))
                        .orTimeout(writeTimeout, TimeUnit.SECONDS)
                        .join();
            }
            logger.info("Export completed successfully.");
        } catch (CompletionException e) {
            throw unwrapCompletionException(e);
        } catch (LogParseException | LogFileNotFoundException | ExportCommandException e) {
            throw e;
        } catch (Exception e) {
            throw new ExportCommandException("Export to storage failed", e);
        }
        return 0;
    }

    private static RuntimeException unwrapCompletionException(CompletionException e) {
        Throwable cause = e.getCause();
        while (cause instanceof CompletionException ce) {
            cause = ce.getCause();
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
                    elasticSearchUser, elasticSearchPassword, elasticSearchInsecure,
                    elasticSearchDeterministicIds, elasticSearchRefreshInterval);
            case opensearch -> StorageWriterFactory.createOpenSearchWriter(
                    openSearchHosts, openSearchIndex, openSearchApiKey,
                    openSearchUser, openSearchPassword, openSearchInsecure,
                    openSearchDeterministicIds, openSearchRefreshInterval);
            case logstash -> StorageWriterFactory.createLogstashWriter(
                    logstashHosts, logstashIndex, logstashInsecure, logstashCursorFile);
            case loki -> StorageWriterFactory.createLokiWriter(
                    lokiUrl, lokiBearerToken, lokiUser, lokiPassword,
                    lokiTenantId, lokiInsecure, lokiCursorFile, lokiProtobuf);
            case alloy -> StorageWriterFactory.createAlloyWriter(
                    alloyUrl, alloyBearerToken, alloyUser, alloyPassword,
                    alloyInsecure, alloyCursorFile);
            case victorialogs -> StorageWriterFactory.createVictoriaLogsWriter(
                    new VictoriaLogsWriterParams(
                            victoriaLogsUrl, victoriaLogsBearerToken, victoriaLogsUser, victoriaLogsPassword,
                            victoriaLogsAccountId, victoriaLogsProjectId, victoriaLogsInsecure, victoriaLogsCursorFile,
                            victoriaLogsGzip, victoriaLogsMsgField, victoriaLogsTimeField, victoriaLogsStreamFields));
            case stdout -> throw new IllegalStateException("stdout target should not use createWriter");
        };
    }

    // --- Readers ---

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

    private void printError(String message) {
        logger.error(message);
        spec.commandLine().getErr().println(message);
    }
}
