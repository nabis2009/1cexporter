package com.onec.log.exporter.file;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;
import com.onec.log.core.util.ObjectMapperFactory;
import com.onec.log.model.EventLogItem;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Formats {@link EventLogItem} instances into JSON, CSV, or structured log strings.
 */
public final class FileOutputFormatter {

    private static final JsonMapper OBJECT_MAPPER = ObjectMapperFactory.createDefault();

    public static final String CSV_HEADER =
            "DateTime,TransactionStatus,TransactionDateTime,TransactionNumber,UserUuid,User,Computer,Application,Connection,Event,Severity,Comment,MetadataUuid,Metadata,Data,DataPresentation,Server,MainPort,AddPort,Session";

    private FileOutputFormatter() {}

    public static String toJson(EventLogItem item) throws JacksonException {
        return OBJECT_MAPPER.writeValueAsString(item);
    }

    public static String toCsv(EventLogItem item) {
        return String.join(",",
                escapeCsv(item.getDateTime().toString()),
                escapeCsv(item.getTransactionStatus().getValue()),
                escapeCsv(item.getTransactionDateTime() != null ? item.getTransactionDateTime().toString() : null),
                String.valueOf(item.getTransactionNumber()),
                escapeCsv(item.getUserUuid()),
                escapeCsv(item.getUser()),
                escapeCsv(item.getComputer()),
                escapeCsv(item.getApplication()),
                String.valueOf(item.getConnection()),
                escapeCsv(item.getEvent()),
                escapeCsv(item.getSeverity().getValue()),
                escapeCsv(item.getComment()),
                escapeCsv(item.getMetadataUuid()),
                escapeCsv(item.getMetadata()),
                escapeCsv(item.getData()),
                escapeCsv(item.getDataPresentation()),
                escapeCsv(item.getServer()),
                String.valueOf(item.getMainPort()),
                String.valueOf(item.getAddPort()),
                String.valueOf(item.getSession())
        );
    }

    public static String toLog(EventLogItem item) {
        var sb = new StringBuilder();

        var zdt = item.getDateTime().atZone(ZoneId.systemDefault());
        sb.append(zdt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));

        sb.append(" [");
        sb.append(item.getSeverity().getValue());
        sb.append("] ");

        sb.append(escapeLogValue(item.getEvent()));

        appendLogField(sb, "user", item.getUser());
        appendLogField(sb, "userUuid", item.getUserUuid());
        appendLogField(sb, "computer", item.getComputer());
        appendLogField(sb, "app", item.getApplication());
        appendLogField(sb, "connection", item.getConnection());
        appendLogField(sb, "session", item.getSession());
        appendLogField(sb, "metadata", item.getMetadata());
        appendLogField(sb, "metadataUuid", item.getMetadataUuid());
        appendLogField(sb, "comment", item.getComment());
        appendLogField(sb, "data", item.getData());
        appendLogField(sb, "dataPresentation", item.getDataPresentation());
        appendLogField(sb, "server", item.getServer());
        appendLogField(sb, "mainPort", item.getMainPort());
        appendLogField(sb, "addPort", item.getAddPort());
        appendLogField(sb, "txStatus", item.getTransactionStatus().getValue());
        appendLogField(sb, "txDateTime", item.getTransactionDateTime() != null ? item.getTransactionDateTime().toString() : null);
        appendLogField(sb, "txNumber", item.getTransactionNumber());

        return sb.toString();
    }

    public static String escapeCsv(String value) {
        if (value == null) return "";
        boolean needsQuoting = value.contains(",") || value.contains("\n") || value.contains("\r") || value.contains("\"");
        if (needsQuoting) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    static String format(EventLogItem item, FileExportFormat exportFormat) {
        try {
            return switch (exportFormat) {
                case JSON -> toJson(item);
                case CSV -> toCsv(item);
                case LOG -> toLog(item);
            };
        } catch (JacksonException e) {
            throw new FileStorageException("Failed to format event log item as " + exportFormat, e);
        }
    }

    private static void appendLogField(StringBuilder sb, String key, String value) {
        if (value != null && !value.isEmpty()) {
            sb.append(' ').append(key).append("=\"").append(escapeLogValue(value)).append('"');
        }
    }

    private static void appendLogField(StringBuilder sb, String key, long value) {
        if (value != 0) {
            sb.append(' ').append(key).append('=').append(value);
        }
    }

    private static String escapeLogValue(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
