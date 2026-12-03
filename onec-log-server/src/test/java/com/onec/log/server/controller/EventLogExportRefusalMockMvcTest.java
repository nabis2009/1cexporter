package com.onec.log.server.controller;

import com.onec.log.manager.Configuration;
import com.onec.log.manager.ExportersManager;
import com.onec.log.server.service.EventLogSearchService;
import com.onec.log.server.service.ExportConcurrencyLimiter;
import org.junit.jupiter.api.AfterEach;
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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Закрепляет вид отказа, когда выгрузка отбита исчерпанием слотов: клиент обязан отличить «сейчас
 * занято, повтори» от отказа хранилища и от оборванного тела.
 *
 * <p>Слот занимает настоящий {@link ExportConcurrencyLimiter} из контекста — ровно так же, как его
 * занимает выгрузка в полёте. Мока здесь нет намеренно: подменённый лимитер доказывал бы только
 * то, что контроллер умеет ловить исключение, а не то, что лимит вообще срабатывает.
 *
 * <p>Здесь проверяется только вид ответа. Что лимит вообще срабатывает под настоящими
 * параллельными запросами — в {@code EventLogExportConcurrencyIntegrationTest}: MockMvc не
 * поднимает контейнер и о потоках Tomcat ничего не знает.
 */
@SpringBootTest(properties = "onec.log.query.max-concurrent-exports=1")
class EventLogExportRefusalMockMvcTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ExportConcurrencyLimiter limiter;

    @MockitoBean
    private EventLogSearchService searchService;

    private MockMvc mockMvc;
    private final CountDownLatch releaseSlot = new CountDownLatch(1);
    private Thread slotHolder;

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
    void setUp() throws Exception {
        mockMvc = MockMvcBuilders
                .webAppContextSetup(context)
                .apply(springSecurity())
                .build();

        CountDownLatch slotTaken = new CountDownLatch(1);
        slotHolder = new Thread(() -> limiter.run(() -> {
            slotTaken.countDown();
            try {
                releaseSlot.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }), "export-slot-holder");
        slotHolder.start();
        assertThat(slotTaken.await(5, TimeUnit.SECONDS))
                .as("единственный слот должен быть занят до запроса, иначе тест проверяет не ту ветку")
                .isTrue();
    }

    @AfterEach
    void tearDown() throws Exception {
        releaseSlot.countDown();
        slotHolder.join(5_000);
    }

    @Test
    @WithMockUser
    void exportBeyondTheLimitIsRefusedWithRetryAfter() throws Exception {
        mockMvc.perform(get("/api/events/export?format=json"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "10"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("Too many concurrent exports")))
                // Число настроенных слотов — подробность устройства сервера: она нужна в логе,
                // но не в теле ответа, и документация не должна цитировать её как контракт.
                .andExpect(content().string(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("slot"))));

        // Отказ до первого байта: заголовки выгрузки не должны протечь в ответ об ошибке, иначе
        // клиент сохранит тело ошибки под именем events.json.
        verifyNoInteractions(searchService);
    }

    @Test
    @WithMockUser
    void refusedExportDoesNotLeakDownloadHeaders() throws Exception {
        mockMvc.perform(get("/api/events/export?format=csv"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Content-Disposition"));
    }
}
