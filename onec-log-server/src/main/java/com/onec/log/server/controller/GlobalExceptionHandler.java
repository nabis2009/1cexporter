package com.onec.log.server.controller;

import com.onec.log.server.service.PersistenceException;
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
    public ResponseEntity<Map<String, String>> handleValidationExceptions(MethodArgumentNotValidException ex) {
        Map<String, String> errors = new HashMap<>();
        ex.getBindingResult().getAllErrors().forEach(error -> {
            String fieldName = error instanceof FieldError fieldError ? fieldError.getField() : error.getObjectName();
            String errorMessage = error.getDefaultMessage();
            errors.put(fieldName, errorMessage);
        });
        return new ResponseEntity<>(errors, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Map<String, String>> handleMethodValidationExceptions(HandlerMethodValidationException ex) {
        Map<String, String> errors = new HashMap<>();
        ex.getParameterValidationResults().forEach(result ->
                result.getResolvableErrors().forEach(error -> {
                    String paramName = result.getMethodParameter().getParameterName();
                    errors.put(paramName != null ? paramName : "unknown", error.getDefaultMessage());
                })
        );
        return new ResponseEntity<>(errors, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> handleResponseStatusExceptions(ResponseStatusException ex) {
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, ex.getReason() != null ? ex.getReason() : ex.getStatusCode().toString());
        return new ResponseEntity<>(error, HttpStatus.valueOf(ex.getStatusCode().value()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> handleHttpMessageNotReadable(HttpMessageNotReadableException ex) {
        if (log.isDebugEnabled()) {
            log.debug("Malformed request body: {}", sanitize(ex.getMessage()));
        }
        Map<String, String> error = Map.of(RESPONSE_ERROR, "Malformed request body");
        return new ResponseEntity<>(error, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, String>> handleNoResourceFound(NoResourceFoundException ex) {
        log.debug("Static resource not found: {}", ex.getResourcePath());
        Map<String, String> error = Map.of(RESPONSE_ERROR, "Not found");
        return new ResponseEntity<>(error, HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(PersistenceException.class)
    public ResponseEntity<Map<String, String>> handlePersistenceException(PersistenceException ex) {
        if (log.isErrorEnabled()) {
            log.error("Failed to persist server state: {}", sanitize(ex.getMessage()), ex);
        }
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, "Failed to save changes; please retry");
        return new ResponseEntity<>(error, HttpStatus.SERVICE_UNAVAILABLE);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleGeneralExceptions(Exception ex) {
        if (log.isErrorEnabled()) {
            log.error("Unhandled exception: {} - {}", ex.getClass().getName(), sanitize(ex.getMessage()));
        }
        Map<String, String> error = new HashMap<>();
        error.put(RESPONSE_ERROR, "Internal server error");
        return new ResponseEntity<>(error, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private String sanitize(String message) {
        if (message == null) {
            return "null";
        }
        return SENSITIVE_PATTERN.matcher(message).replaceAll("$1=***");
    }
}
