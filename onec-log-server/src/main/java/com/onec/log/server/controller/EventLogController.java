package com.onec.log.server.controller;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SequenceWriter;
import com.onec.log.core.exception.StorageException;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.server.service.EventLogSearchService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.PrintWriter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/events")
@Tag(name = "Events", description = "Event log entries API")
public class EventLogController {

    private static final Set<String> SUPPORTED_FORMATS = Set.of("json", "csv");
    private static final String CSV_FORMULA_PREFIXES = "=+-@\t\r";

    private final JsonMapper objectMapper;
    private final EventLogSearchService searchService;

    public EventLogController(JsonMapper objectMapper, EventLogSearchService searchService) {
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.searchService = Objects.requireNonNull(searchService);
    }

    @Operation(summary = "Search event log entries")
    @GetMapping
    public EventLogPageDto search(
            @RequestParam(name = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(name = "size", defaultValue = "50") @Min(1) @Max(1000) int size,
            @RequestParam(name = "level", required = false) String level,
            @RequestParam(name = "module", required = false) String module,
            @RequestParam(name = "event", required = false) String event,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to) {
        try {
            return searchService.search(page, size, level, module, event, from, to);
        } catch (DateTimeParseException | IllegalArgumentException | StorageException e) {
            throw mapToResponseStatus(e);
        }
    }

    @Operation(summary = "Export event log entries")
    @GetMapping("/export")
    public void export(
            @RequestParam(name = "format", defaultValue = "json") String format,
            @RequestParam(name = "level", required = false) String level,
            @RequestParam(name = "module", required = false) String module,
            @RequestParam(name = "event", required = false) String event,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            HttpServletResponse response) throws IOException {
        if (!SUPPORTED_FORMATS.contains(format.toLowerCase())) {
            throw new ResponseStatusException(BAD_REQUEST,
                    "Unsupported format: '%s'. Supported formats: %s".formatted(format, SUPPORTED_FORMATS));
        }

        try {
            if ("csv".equalsIgnoreCase(format)) {
                streamCsv(level, module, event, from, to, response);
            } else {
                streamJson(level, module, event, from, to, response);
            }
        } catch (DateTimeParseException | IllegalArgumentException | StorageException e) {
            throw mapToResponseStatus(e);
        }
    }

    private static ResponseStatusException mapToResponseStatus(Exception e) {
        return switch (e) {
            case DateTimeParseException ex -> new ResponseStatusException(BAD_REQUEST, ex.getMessage(), ex);
            case IllegalArgumentException ex -> new ResponseStatusException(BAD_REQUEST, ex.getMessage(), ex);
            case StorageTimeoutException ex -> new ResponseStatusException(GATEWAY_TIMEOUT,
                    "Storage query timed out", ex);
            case StorageUnavailableException ex -> new ResponseStatusException(SERVICE_UNAVAILABLE,
                    "Storage backend is temporarily unavailable", ex);
            case StorageException ex -> new ResponseStatusException(INTERNAL_SERVER_ERROR,
                    "Failed to query events from storage", ex);
            default -> new ResponseStatusException(INTERNAL_SERVER_ERROR, e.getMessage(), e);
        };
    }

    private void streamJson(String level, String module, String event,
                            String from, String to,
                            HttpServletResponse response) throws IOException {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"events.json\"");

        try (SequenceWriter seqWriter = objectMapper.writer()
                .writeValuesAsArray(response.getOutputStream())) {
            searchService.exportBatched(level, module, event, from, to,
                    batch -> {
                        try {
                            seqWriter.writeAll(batch);
                        } catch (RuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new StreamingExportException("Failed to write JSON batch", e);
                        }
                    });
        } catch (StreamingExportException e) {
            throw new IOException("JSON streaming export failed: " + e.getMessage(), e.getCause());
        }
    }

    private void streamCsv(String level, String module, String event,
                           String from, String to,
                           HttpServletResponse response) throws IOException {
        response.setContentType("text/csv");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"events.csv\"");

        PrintWriter writer = response.getWriter();
        writer.println("dateTime,level,event,module,user,status,comment");

        try {
            searchService.exportBatched(level, module, event, from, to,
                    batch -> {
                        for (EventLogEntryDto e : batch) {
                            writer.println(
                                    csvValue(e.getDateTime()) + "," +
                                    csvValue(e.getLevel()) + "," +
                                    csvValue(e.getEvent()) + "," +
                                    csvValue(e.getModule()) + "," +
                                    csvValue(e.getUser()) + "," +
                                    csvValue(e.getStatus()) + "," +
                                    csvValue(e.getComment()));
                        }
                        if (writer.checkError()) {
                            throw new StreamingExportException("CSV write error detected", null);
                        }
                    });
        } catch (StreamingExportException e) {
            throw new IOException("CSV streaming export failed: " + e.getMessage(), e.getCause());
        }

        writer.flush();
    }

    private static class StreamingExportException extends RuntimeException {
        StreamingExportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static String csvValue(String value) {
        if (value == null) return "";
        if (!value.isEmpty() && CSV_FORMULA_PREFIXES.indexOf(value.charAt(0)) >= 0) {
            return "\"'" + value.replace("\"", "\"\"") + "\"";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
