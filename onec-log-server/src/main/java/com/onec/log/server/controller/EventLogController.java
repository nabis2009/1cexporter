package com.onec.log.server.controller;

import java.util.Locale;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.SequenceWriter;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.exception.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.onec.log.core.exception.StorageTimeoutException;
import com.onec.log.core.exception.StorageUnavailableException;
import com.onec.log.server.dto.EventLogEntryDto;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.server.service.EventLogSearchService;
import com.onec.log.server.service.ExportCancelledException;
import com.onec.log.server.service.ExportCapacityExceededException;
import com.onec.log.server.service.ExportConcurrencyLimiter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpHeaders;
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

    private static final Logger log = LoggerFactory.getLogger(EventLogController.class);

    /** Статический потолок номера страницы; фактическую границу задаёт {@code max-search-offset}. */
    private static final int MAX_PAGE = 1_000_000;

    private static final Set<String> SUPPORTED_FORMATS = Set.of("json", "csv");
    private static final String CSV_FORMULA_PREFIXES = "=+-@\t\r";

    /**
     * Подсказка клиенту в {@code Retry-After}, когда выгрузка отбита остановкой приложения.
     *
     * <p>Число намеренно грубое: сколько займёт перезапуск, приложение не знает и знать не может —
     * это решает тот, кто его останавливал. Обещать точность здесь нечем, а не прислать заголовок
     * вовсе означало бы оставить клиента без единственной подсказки, что запрос имеет смысл
     * повторить.
     */
    private static final String SHUTDOWN_RETRY_AFTER_SECONDS = "30";

    /**
     * Подсказка клиенту в {@code Retry-After}, когда выгрузка отбита занятостью всех слотов.
     *
     * <p>Меньше, чем при остановке: там ждать перезапуска, здесь — завершения чужой выгрузки,
     * которая уже идёт. Точного числа снова нет и быть не может — сколько осталось идти чужой
     * выборке, приложение не знает, — но порядок величины другой, и отдавать те же 30 секунд
     * значило бы держать клиента дольше, чем нужно.
     */
    private static final String CAPACITY_RETRY_AFTER_SECONDS = "10";

    /**
     * Текст отказа по занятости слотов — фиксированный и принадлежит контроллеру, как у соседних
     * случаев в {@link #mapToResponseStatus}.
     *
     * <p>Сообщение исключения сюда не отдаётся сознательно: оно называет настроенное число слотов
     * и полезно в логе, но в теле ответа это подробность устройства сервера, которую клиент ни на
     * что употребить не может, а документация начала бы цитировать значение конфигурации как
     * контракт.
     */
    private static final String CAPACITY_REFUSAL_REASON =
            "Too many concurrent exports are in progress; retry later";

    private final JsonMapper objectMapper;
    private final EventLogSearchService searchService;
    private final CancellationToken shutdownToken;
    private final ExportConcurrencyLimiter exportLimiter;

    public EventLogController(JsonMapper objectMapper, EventLogSearchService searchService,
                              CancellationToken shutdownToken,
                              ExportConcurrencyLimiter exportLimiter) {
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.searchService = Objects.requireNonNull(searchService);
        this.shutdownToken = Objects.requireNonNull(shutdownToken);
        this.exportLimiter = Objects.requireNonNull(exportLimiter);
    }

    @Operation(summary = "Search event log entries")
    @GetMapping
    public EventLogPageDto search(
            // @Max здесь — статический потолок и источник maximum в OpenAPI, но он НЕ заменяет
            // проверку смещения в сервисе: page <= max не ограничивает произведение page * size.
            // При size=1000 разрешённая этой аннотацией страница даёт смещение в миллиард.
            @Parameter(description = "Номер страницы (с нуля). Фактическую границу задаёт "
                    + "onec.log.query.max-search-offset / size, а не только этот максимум.")
            @RequestParam(name = "page", defaultValue = "0") @Min(0) @Max(MAX_PAGE) int page,
            @Parameter(description = "Размер страницы, 1..1000.")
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
        if (!SUPPORTED_FORMATS.contains(format.toLowerCase(Locale.ROOT))) {
            throw new ResponseStatusException(BAD_REQUEST,
                    "Unsupported format: '%s'. Supported formats: %s".formatted(format, SUPPORTED_FORMATS));
        }

        try {
            // Лимитер обнимает всю выгрузку, а не только её начало: слот занят ровно столько,
            // сколько запрос держит поток Tomcat, — иначе ограничивалась бы частота запусков,
            // а не число одновременно занятых потоков, то есть не тот ресурс.
            exportLimiter.run(() -> {
                if ("csv".equalsIgnoreCase(format)) {
                    streamCsv(level, module, event, from, to, response);
                } else {
                    streamJson(level, module, event, from, to, response);
                }
            });
        } catch (DateTimeParseException | IllegalArgumentException | StorageException
                 | ExportCancelledException | ExportCapacityExceededException e) {
            throw abortOrMapToStatus(e, response);
        }
    }

    /**
     * Превращает отказ выгрузки в ответ: либо в HTTP-статус, либо в признак обрыва внутри тела.
     *
     * <p>Проверка ровно одна и стоит здесь, а не в {@code streamJson}/{@code streamCsv}: те уже
     * заворачивают ошибку записи в {@link IOException} и выпускают её наружу, а ответ «200 с
     * обрезкой» рождается именно тут — {@link ResponseStatusException} на закоммиченном ответе
     * ничего не меняет, статус и заголовки уже ушли клиенту. Клиент видел усечённую выгрузку
     * с кодом 200 и считал её полной.
     *
     * <p><b>После коммита заголовков сигнал живёт в теле, а не в транспорте.</b> Заманчиво было бы
     * не дослать терминирующий chunk и дать клиенту ошибку уровня протокола, но из контроллера это
     * недостижимо: проброшенное исключение контейнер обрабатывает штатно и ответ всё равно
     * завершает корректно, дописывая {@code 0\r\n\r\n}. Проверено на реальном порту сырым
     * сокетом — см. {@code EventLogExportAbortIntegrationTest}. Поэтому признак неполноты
     * передаётся данными:
     * <ul>
     *   <li><b>JSON</b> — массив остаётся незакрытым: {@code streamJson} зовёт
     *       {@code SequenceWriter.close()} (он и дописывает {@code ]}) только на успешном пути;</li>
     *   <li><b>CSV</b> — дописывается строка {@code #ERROR: export aborted before completion},
     *       потому что структурного терминатора у формата нет и усечённый файл выглядит валидным.</li>
     * </ul>
     *
     * <p>Контракт зафиксирован в {@code docs/API.md}: клиент обязан проверять завершённость тела,
     * а не только код ответа. Исключение отсюда пробрасывается ради логов и прекращения обработки,
     * на то, что увидит клиент, оно уже не влияет.
     */
    private ResponseStatusException abortOrMapToStatus(Exception e, HttpServletResponse response)
            throws IOException {
        boolean cancelled = e instanceof ExportCancelledException;
        if (!response.isCommitted()) {
            // Заголовки ещё не ушли — отвечаем статусом. reset() снимает буфер и выставленные
            // потоковой веткой Content-Type/Content-Disposition: без него клиент сохранил бы тело
            // ошибки под именем events.json / events.csv, а в CSV к нему прилипла бы ещё и
            // строка заголовков. Делается для любого отказа, а не только для отмены: раньше
            // CSV до этой ветки не доходил вовсе — сентинел с его flush() коммитил ответ
            // раньше, — и разбираться, чем «чужие» заголовки в ответе об ошибке лучше здесь,
            // чем в отменённой выгрузке, не на чем.
            response.reset();
            String retryAfter = retryAfterSecondsFor(e);
            if (retryAfter != null) {
                response.setHeader(HttpHeaders.RETRY_AFTER, retryAfter);
            }
            return mapToResponseStatus(e);
        }
        if (cancelled) {
            log.info("Export cancelled after the response was committed — the body is left "
                    + "incomplete (unterminated JSON array or #ERROR line in CSV) so the client "
                    + "can tell it is not a full export");
        } else {
            log.error("Export failed after the response was committed — the body is left incomplete "
                    + "(unterminated JSON array or #ERROR line in CSV) so the client can tell "
                    + "it is not a full export", e);
        }
        throw new IOException("Export aborted after response commit", e);
    }

    /**
     * Через сколько секунд повторять — или {@code null}, если повторять незачем.
     *
     * <p>Отдельный {@code switch} рядом с {@link #mapToResponseStatus}, а не проверка типа по
     * месту: подсказка о повторе — свойство отказа, такое же как его статус, и держать её в
     * ветвлении внутри {@code abortOrMapToStatus} значило бы разносить по разным местам два ответа
     * на один и тот же вопрос «что это за отказ».
     */
    private static String retryAfterSecondsFor(Exception e) {
        return switch (e) {
            case ExportCancelledException _ -> SHUTDOWN_RETRY_AFTER_SECONDS;
            case ExportCapacityExceededException _ -> CAPACITY_RETRY_AFTER_SECONDS;
            default -> null;
        };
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
            case ExportCancelledException ex -> new ResponseStatusException(SERVICE_UNAVAILABLE,
                    "Server is shutting down; the export was aborted before any data was sent", ex);
            case ExportCapacityExceededException ex -> new ResponseStatusException(SERVICE_UNAVAILABLE,
                    CAPACITY_REFUSAL_REASON, ex);
            default -> new ResponseStatusException(INTERNAL_SERVER_ERROR, e.getMessage(), e);
        };
    }

    private void streamJson(String level, String module, String event,
                            String from, String to,
                            HttpServletResponse response) throws IOException {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"events.json\"");

        SequenceWriter seqWriter = objectMapper.writer()
                .writeValuesAsArray(response.getOutputStream());
        boolean completed = false;
        try {
            searchService.exportBatched(level, module, event, from, to, shutdownToken,
                    batch -> {
                        try {
                            seqWriter.writeAll(batch);
                        } catch (RuntimeException e) {
                            throw e;
                        } catch (Exception e) {
                            throw new StreamingExportException("Failed to write JSON batch", e);
                        }
                    });
            completed = true;
        } catch (StreamingExportException e) {
            throw new IOException("JSON streaming export failed: " + e.getMessage(), e.getCause());
        } finally {
            // Закрывать writer ТОЛЬКО на успешном пути. close() дописывает ']', то есть делает
            // тело синтаксически корректным JSON-массивом — и оборванная выгрузка становится
            // неотличимой от полной. Оставленный незакрытым массив и есть сигнал об обрыве:
            // любой парсер на нём упадёт.
            //
            // Заманчивая альтернатива — оборвать соединение, не дослав терминирующий chunk, —
            // не работает: проброшенное из контроллера исключение контейнер обрабатывает штатно и
            // ответ всё равно завершает корректно (проверено на реальном порту, см.
            // EventLogExportAbortIntegrationTest). Сигнал возможен только в самих данных.
            //
            // Ресурс при этом не течёт: seqWriter обёрнут вокруг потока ответа, который закрывает
            // контейнер.
            if (completed) {
                seqWriter.close();
            }
        }
    }

    /**
     * Дописывает признак обрыва в CSV — но только тогда, когда сказать правду статусом уже нельзя.
     *
     * <p>Проверка коммита здесь не оптимизация, а условие работы {@code 503} на незакоммиченном
     * ответе: {@code flush()} ниже сам коммитит ответ, и безусловный сентинел лишал бы CSV честного
     * статуса в единственном случае, когда тот ещё доступен. JSON такой проблемы не имеет —
     * он в буфер только пишет, — и без этой проверки два формата вели бы себя по-разному на одном
     * и том же отказе.
     *
     * <p>Незакоммиченное тело всё равно снимается {@code response.reset()} в
     * {@link #abortOrMapToStatus}, так что дописывать в него нечего.
     *
     * <p>{@link PrintWriter} глотает {@link IOException}, поэтому запись на уже сломанном
     * соединении безопасна и молча ничего не сделает — проверять {@code checkError()} тут нечего:
     * если сентинел не дошёл, клиент и так увидит оборванный поток.
     */
    private static void writeCsvAbortSentinelIfCommitted(HttpServletResponse response,
                                                         PrintWriter writer) {
        if (!response.isCommitted()) {
            return;
        }
        writer.println("#ERROR: export aborted before completion");
        writer.flush();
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
            searchService.exportBatched(level, module, event, from, to, shutdownToken,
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
            writeCsvAbortSentinelIfCommitted(response, writer);
            throw new IOException("CSV streaming export failed: " + e.getMessage(), e.getCause());
        } catch (RuntimeException e) {
            // У CSV нет структурного терминатора, поэтому незавершённость выразить нечем:
            // обрезанный файл выглядит как валидный. Признак обрыва приходится писать в тело.
            writeCsvAbortSentinelIfCommitted(response, writer);
            throw e;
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
