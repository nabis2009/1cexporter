package com.onec.log.server.controller;

import com.onec.log.core.CancellationToken;
import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.dto.EventLogPageDto;
import com.onec.log.server.service.EventLogSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class EventLogControllerMockMvcTest {

    @Autowired
    private WebApplicationContext context;

    @MockitoBean
    private EventLogSearchService searchService;

    private MockMvc mockMvc;

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        Configuration configuration() {
            return mock(Configuration.class);
        }

        @Bean
        @Primary
        ExportersManager exportersManager() {
            return mock(ExportersManager.class);
        }
    }

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();
    }

    // --- Valid requests ---

    @Test
    @WithMockUser
    void search_withValidDefaults_shouldReturn200() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(50)
                .totalPages(0)
                .build();
        when(searchService.search(0, 50, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.pageSize").value(50))
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    @WithMockUser
    void search_withValidParameters_shouldReturn200() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(10)
                .page(2)
                .pageSize(25)
                .totalPages(1)
                .build();
        when(searchService.search(2, 25, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events")
                        .param("page", "2")
                        .param("size", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.pageSize").value(25));
    }

    @Test
    @WithMockUser
    void search_withSizeExactlyMax_shouldReturn200() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(1000)
                .totalPages(0)
                .build();
        when(searchService.search(0, 1000, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events")
                        .param("size", "1000"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser
    void search_withSizeOne_shouldReturn200() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(1)
                .totalPages(0)
                .build();
        when(searchService.search(0, 1, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events")
                        .param("size", "1"))
                .andExpect(status().isOk());
    }

    @Test
    @WithMockUser
    void search_withPageZero_shouldReturn200() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(50)
                .totalPages(0)
                .build();
        when(searchService.search(0, 50, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events")
                        .param("page", "0"))
                .andExpect(status().isOk());
    }

    // --- Validation violations ---
    // @Validated + @Min/@Max on @RequestParam triggers HandlerMethodValidationException.
    // GlobalExceptionHandler returns 400 BAD_REQUEST with parameter-level error details.
    // The service layer is never invoked when validation fails.

    @Test
    @WithMockUser
    void search_withPageMinusOne_shouldRejectAndNotCallService() throws Exception {
        mockMvc.perform(get("/api/events")
                        .param("page", "-1"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    @Test
    @WithMockUser
    void search_withSizeZero_shouldRejectAndNotCallService() throws Exception {
        mockMvc.perform(get("/api/events")
                        .param("size", "0"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    @Test
    @WithMockUser
    void search_withPageAboveMax_shouldRejectAndNotCallService() throws Exception {
        // Статический потолок страницы: до сервиса такой запрос не доходит вовсе.
        mockMvc.perform(get("/api/events")
                        .param("page", "1000001"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    @Test
    @WithMockUser
    void search_withOffsetOverflowingInt_shouldReturnBadRequestWithLimitInBody() throws Exception {
        // Значения проходят @Min/@Max поштучно, а их произведение — нет: это ровно тот вход,
        // который раньше переполнял int и давал отрицательный offset.
        when(searchService.search(anyInt(), anyInt(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException(
                        "Requested offset 1000000000 (page=1000000, size=1000) exceeds the maximum "
                                + "allowed search offset 100000; narrow the filters or use the export endpoint"));

        mockMvc.perform(get("/api/events")
                        .param("page", "1000000")
                        .param("size", "1000"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("search offset")));
    }

    @Test
    @WithMockUser
    void search_withSizeAboveMax_shouldRejectAndNotCallService() throws Exception {
        mockMvc.perform(get("/api/events")
                        .param("size", "1001"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    @Test
    @WithMockUser
    void search_withSizeNegative_shouldRejectAndNotCallService() throws Exception {
        mockMvc.perform(get("/api/events")
                        .param("size", "-5"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    // --- Content-type ---

    @Test
    @WithMockUser
    void search_responseContentType_shouldBeJson() throws Exception {
        var pageDto = EventLogPageDto.builder()
                .items(List.of())
                .totalItems(0)
                .page(0)
                .pageSize(50)
                .totalPages(0)
                .build();
        when(searchService.search(0, 50, null, null, null, null, null)).thenReturn(pageDto);

        mockMvc.perform(get("/api/events"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    // --- Security ---

    @Test
    void search_withoutAuthentication_shouldReturn401() throws Exception {
        mockMvc.perform(get("/api/events"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void export_withoutAuthentication_shouldReturn401() throws Exception {
        mockMvc.perform(get("/api/events/export"))
                .andExpect(status().isUnauthorized());
    }

    // --- Export ---

    @Test
    @WithMockUser
    void export_withUnsupportedFormat_shouldRejectAndNotCallService() throws Exception {
        mockMvc.perform(get("/api/events/export")
                        .param("format", "xml"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(searchService);
    }

    @SuppressWarnings("unchecked")
    @Test
    @WithMockUser
    void export_withValidJsonFormat_shouldReturn200() throws Exception {
        doNothing().when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));

        mockMvc.perform(get("/api/events/export")
                        .param("format", "json"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"));
    }

    @SuppressWarnings("unchecked")
    @Test
    @WithMockUser
    void export_withValidCsvFormat_shouldReturn200() throws Exception {
        doNothing().when(searchService).exportBatched(
                isNull(), isNull(), isNull(), isNull(), isNull(),
                any(CancellationToken.class), any(Consumer.class));

        mockMvc.perform(get("/api/events/export")
                        .param("format", "csv"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/csv"));
    }
}
