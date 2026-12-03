package com.onec.log.server.health;

import com.onec.log.manager.ExportersManager;
import com.onec.log.server.service.RegistrationLaunchFailureStore;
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
        @DisplayName("should report dead watchers as a count without paths and without changing status")
        void shouldReportDeadWatchersAsDetail() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(2);
            when(exportersManager.getDeadWatcherFolders())
                    .thenReturn(List.of("/opt/1cv8/srvinfo", "/mnt/cluster-2"));

            Health health = indicator.health();

            // Именно UP: эндпоинт опрашивает анонимный Docker HEALTHCHECK, и DOWN из-за
            // потерянного watcher'а перезапускал бы работающий контейнер.
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("watchersDead", 2);
            // #103: пути каталогов ФС не должны попадать в /actuator/health — детали открываются
            // анонимно одной настройкой show-details=always.
            assertThat(health.getDetails().toString())
                    .doesNotContain("/opt/1cv8/srvinfo", "/mnt/cluster-2");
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
            // Ноль — значимый ответ, а не отсутствие детали: «отказов нет» не должно читаться как
            // «версия без этой детали».
            assertThat(health.getDetails()).containsEntry("failingExporters", 0);
        }

        @Test
        @DisplayName("should report failing exporters as a bare number without changing status")
        void shouldReportFailingExportersAsANumber() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(4);
            when(exportersManager.getFailingExportersCount()).thenReturn(3);

            Health health = indicator.health();

            // Именно UP при любом числе отказов: DOWN перезапускал бы через Docker HEALTHCHECK
            // контейнер, в котором остальные экспортёры работают.
            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("failingExporters", 3);
        }

        @Test
        @DisplayName("should report failed registrations as a count without paths and keep UP")
        void shouldReportFailedRegistrationsAsCountWithoutPaths() {
            var launchFailureStore = new RegistrationLaunchFailureStore();
            launchFailureStore.recordFailure("folder-1", "/mnt/unmounted-cluster", List.of("s1"),
                    new IllegalStateException("Cluster folder does not exist: /mnt/unmounted-cluster"));
            var indicatorWithStore = new ExportersHealthIndicator(
                    Optional.of(exportersManager), Optional.of(launchFailureStore));
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(0);

            Health health = indicatorWithStore.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("failedRegistrations", 1);
            assertThat(health.getDetails().toString()).doesNotContain("/mnt/unmounted-cluster");
        }

        @Test
        @DisplayName("should report watchersReadFailed as a count without paths and keep UP (#162)")
        void shouldReportWatchersReadFailedAsCountWithoutPaths() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(2);
            when(exportersManager.getFailingReadWatchersCount()).thenReturn(2);

            Health health = indicator.health();

            assertThat(health.getStatus()).isEqualTo(Status.UP);
            assertThat(health.getDetails()).containsEntry("watchersReadFailed", 2);
            assertThat(health.getDetails()).doesNotContainKey("watchersDead");
        }

        @Test
        @DisplayName("should omit watchersReadFailed when all cluster reads succeeded")
        void shouldOmitWatchersReadFailedWhenZero() {
            when(exportersManager.isRunning()).thenReturn(true);
            when(exportersManager.getActiveExportersCount()).thenReturn(2);
            when(exportersManager.getFailingReadWatchersCount()).thenReturn(0);

            Health health = indicator.health();

            assertThat(health.getDetails()).doesNotContainKey("watchersReadFailed");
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
