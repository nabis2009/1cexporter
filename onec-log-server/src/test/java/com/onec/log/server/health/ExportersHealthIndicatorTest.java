package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ExportersHealthIndicator")
class ExportersHealthIndicatorTest {

    @Mock
    private ExportersManager exportersManager;

    private ExportersHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        indicator = new ExportersHealthIndicator(Optional.of(exportersManager));
    }

    @Nested
    @DisplayName("When exporters are running")
    class WhenRunning {

        @Test
        @DisplayName("should return UP status with active exporters count")
        void shouldReturnUpWithActiveCount() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(5);

            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("activeExporters", 5);
        }


        @Test
        @DisplayName("should report dead watchers as a detail without changing status")
        void shouldReportDeadWatchersAsDetail() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(2);
            when(exportersManager.getDeadWatcherFolders()).thenReturn(List.of("/opt/1cv8/srvinfo"));

            Health health = indicator.health();

            // Именно UP: эндпоинт опрашивает анонимный Docker HEALTHCHECK, и DOWN из-за
            // потерянного watcher'а перезапускал бы работающий контейнер.
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("watchersDead", List.of("/opt/1cv8/srvinfo"));
        }

        @Test
        @DisplayName("should omit watchersDead detail when all watchers are alive")
        void shouldOmitDeadWatchersDetailWhenAllAlive() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(2);
            when(exportersManager.getDeadWatcherFolders()).thenReturn(List.of());

            Health health = indicator.health();

            assertThat(health.getDetails()).doesNotContainKey("watchersDead");
        }

        @Test
        @DisplayName("should return UP with zero exporters")
        void shouldReturnUpWithZeroExporters() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(0);

            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("activeExporters", 0);
        }
    }

    @Nested
    @DisplayName("When exporters are not running")
    class WhenNotRunning {

        @Test
        @DisplayName("should return DOWN status")
        void shouldReturnDownStatus() {
            when(exportersManager.isRunning()).thenReturn(false);

            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        }
    }

    @Nested
    @DisplayName("When no ExportersManager configured")
    class WhenNoManager {

        @Test
        @DisplayName("should return UP status")
        void shouldReturnUpStatus() {
            var indicatorWithoutManager = new ExportersHealthIndicator(Optional.empty());

            Health health = indicatorWithoutManager.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
        }
    }
}
