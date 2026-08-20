package com.onec.log.server.controller;

import com.onec.log.server.service.PersistenceException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String RESPONSE_ERROR = "error";

    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "(password|secret|token|key|credential|authorization)\\s*[=:]\\s*[^\\s,;]+",
            Pattern.CASE_INSENSITIVE
    );

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidationExceptions(MethodArgumentNotValidException ex,
                                                                          HttpServletResponse response) {
        Map<String, String> errors = new HashMap<>();
        ex.getBindingResult().getAllErrors().forEach(error -> {
            String fieldName = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
            String errorMessage = error.getDefaultMessage();
            errors.put(fieldName, errorMessage);
        });
        return respond(response, HttpStatus.BAD_REQUEST, errors);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Map<String, String>> handleMethodValidationExceptions(HandlerMethodValidationException ex,
                                                                                HttpServletResponse response) {
        Map<String, String> errors = new HashMap<>();
        ex.getParameterValidationResults().forEach(result ->
                result.getResolvableErrors().forEach(error -> {
                    String paramName = result.getMethodParameter().getParameterName();
                    errors.put(paramName != null ? paramName : "unknown", error.getDefaultMessage());
                })
        );
        return respond(response, HttpStatus.BAD_REQUEST, errors);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatusExceptions(ResponseStatusException ex,
                                                                              HttpServletResponse response) {
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, ex.getReason() != null ? ex.getReason() : ex.getStatusCode().toString());
        return respond(response, HttpStatus.valueOf(ex.getStatusCode().value()), error);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
                                                                            HttpServletResponse response) {
        if (log.isDebugEnabled()) {
            log.debug("Malformed request body: {}", sanitize(ex.getMessage()));
        }
        Map<String, String> error = Map.of(RESPONSE_ERROR, "Malformed request body");
        return respond(response, HttpStatus.BAD_REQUEST, error);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNoResourceFound(NoResourceFoundException ex,
                                                                     HttpServletResponse response) {
        log.debug("Static resource not found: {}", ex.getResourcePath());
        Map<String, String> error = Map.of(RESPONSE_ERROR, "Not found");
        return respond(response, HttpStatus.NOT_FOUND, error);
    }

    @ExceptionHandler(PersistenceException.class)
    public ResponseEntity<Map<String, String>> handlePersistenceException(PersistenceException ex,
                                                                          HttpServletResponse response) {
        if (log.isErrorEnabled()) {
            log.error("Failed to persist server state: {}", sanitize(ex.getMessage()), ex);
        }
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, "Failed to save changes; please retry");
        return respond(response, HttpStatus.SERVICE_UNAVAILABLE, error);
    }

    /** Последний рубеж для необработанных исключений. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleGeneralExceptions(Exception ex,
                                                                       HttpServletResponse response) {
        if (log.isErrorEnabled()) {
            log.error("Unhandled exception: {} - {}", ex.getClass().getName(), sanitize(ex.getMessage()));
        }
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, "Internal server error");
        return respond(response, HttpStatus.INTERNAL_SERVER_ERROR, error);
    }

    /**
     * Единственная точка, откуда обработчики этого класса отдают ответ.
     *
     * <p>Если ответ уже закоммичен, тело не дописывается и возвращается {@code null}: статус и
     * заголовки ушли клиенту, менять нечего, а попытка дописать делает только хуже. Видно это
     * было на потоковой выгрузке {@code /api/events/export}, которая после отказа хранилища
     * намеренно оставляет тело незавершённым: в JSON поверх оборванного массива приезжал ещё и
     * {@code {"error":"Internal server error"}}, а в CSV та же попытка валилась второй, уже
     * необработанной ошибкой — {@code HttpMessageNotWritableException: No converter for
     * [LinkedHashMap] with preset Content-Type 'text/csv'} — то есть на каждый оборванный экспорт
     * в лог падало два стектрейса, а поведение двух форматов расходилось.
     *
     * <p>Проверка стоит здесь, а не в одном обработчике: дописывать тело в закоммиченный ответ
     * неверно для любого источника исключения. Сегодня остальные пять обработчиков в это
     * состояние не попадают ({@code abortOrMapToStatus} отдаёт {@code ResponseStatusException}
     * только до коммита), но привязывать защиту к текущему набору вызывающих значило бы обещать
     * больше, чем сделано, — и следующий стриминговый эндпоинт наткнулся бы на то же самое.
     *
     * @return {@code null}, если ответ уже отправлен, — {@code HttpEntityMethodProcessor}
     *         трактует это как «запрос обработан, писать нечего»
     */
    private static ResponseEntity<Map<String, String>> respond(HttpServletResponse response,
                                                               HttpStatus status,
                                                               Map<String, String> body) {
        return response.isCommitted() ? null : new ResponseEntity<>(body, status);
    }

    private String sanitize(String message) {
        if (message == null) {
            return "null";
        }
        return SENSITIVE_PATTERN.matcher(message).replaceAll("$1=***");
    }
}
