package com.onec.log.server.controller;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void handleHttpMessageNotReadable_returns400() {
        var ex = new HttpMessageNotReadableException(
                "JSON parse error: Cannot map `null` into type `boolean`", (org.springframework.http.HttpInputMessage) null);

        var result = handler.handleHttpMessageNotReadable(ex, new MockHttpServletResponse());

        assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        assertEquals("Malformed request body", result.getBody().get("error"));
    }

    @Test
    void handleGeneralException_returns500() {
        var ex = new RuntimeException("unexpected");
        var response = new MockHttpServletResponse();

        var result = handler.handleGeneralExceptions(ex, response);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, result.getStatusCode());
        assertEquals("Internal server error", result.getBody().get("error"));
    }

    /**
     * В закоммиченный ответ дописывать нечего: статус и заголовки уже ушли клиенту.
     *
     * <p>Проявлялось на потоковой выгрузке {@code /api/events/export}, которая после отказа
     * хранилища намеренно оставляет тело незавершённым: в JSON поверх оборванного массива
     * дописывался объект ошибки, а в CSV попытка сериализовать {@code Map} в
     * {@code text/csv} валилась второй, уже необработанной ошибкой.
     */
    @Test
    void handleGeneralException_writesNothingWhenResponseAlreadyCommitted() throws Exception {
        var ex = new RuntimeException("failed mid-stream");
        var response = new MockHttpServletResponse();
        response.getOutputStream().write("[{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();

        var result = handler.handleGeneralExceptions(ex, response);

        assertNull(result, "обработчик не должен пытаться дописать тело в отправленный ответ");
        assertEquals("[{\"a\":1}", response.getContentAsString(),
                "тело должно остаться ровно тем, что успело уйти");
    }

    /**
     * Guard стоит в общей точке отдачи ответа, а не в одном обработчике: дописывать тело в
     * закоммиченный ответ неверно для любого источника исключения. Проверяется на обработчике,
     * отличном от последнего рубежа, — иначе тест не отличил бы общую защиту от точечной.
     */
    @Test
    void handleHttpMessageNotReadable_writesNothingWhenResponseAlreadyCommitted() throws Exception {
        var ex = new HttpMessageNotReadableException("boom", (org.springframework.http.HttpInputMessage) null);
        var response = new MockHttpServletResponse();
        response.getOutputStream().write("partial".getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();

        var result = handler.handleHttpMessageNotReadable(ex, response);

        assertNull(result, "обработчик не должен пытаться дописать тело в отправленный ответ");
        assertEquals("partial", response.getContentAsString());
    }
}
