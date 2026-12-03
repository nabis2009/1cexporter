package com.onec.log.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventLogExporterSettingsTest {

    @Test
    void defaultValues() {
        var settings = new EventLogExporterSettings();

        assertThat(settings.getLogFolder()).isNull();
        assertThat(settings.getPortion()).isEqualTo(1_000);
        assertThat(settings.getTimeZone()).isNotNull();
        assertThat(settings.getWritingMaxDop()).isEqualTo(1);
        assertThat(settings.getCollectedFactor()).isEqualTo(2);
        assertThat(settings.getReadingTimeout()).isEqualTo(5);
        assertThat(settings.isLoadArchive()).isFalse();
        assertThat(settings.getSkipEventsBeforeDate()).isNull();
        assertThat(settings.getRetryAttempts()).isEqualTo(3);
        assertThat(settings.getRetryBaseDelayMs()).isEqualTo(1000);
        assertThat(settings.getShutdownGracefulTimeoutSec()).isEqualTo(30);
        assertThat(settings.getShutdownForceTimeoutSec()).isEqualTo(5);
        assertThat(settings.getIdlePauseMs()).isEqualTo(500);
        assertThat(settings.getReferenceResolutionTimeoutSec()).isEqualTo(5);
        assertThat(settings.getLgfCacheMaxSize()).isEqualTo(10_000);
        assertThat(settings.getLgfCacheTtlSec()).isEqualTo(3_600);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -100})
    void portionRejectsInvalidValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setPortion(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void portionAcceptsPositiveValue() {
        var settings = new EventLogExporterSettings();
        settings.setPortion(5000);
        assertThat(settings.getPortion()).isEqualTo(5000);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void writingMaxDopRejectsInvalidValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setWritingMaxDop(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void collectedFactorRejectsInvalidValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setCollectedFactor(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void readingTimeoutRejectsInvalidValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setReadingTimeout(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, -100})
    void retryAttemptsRejectsNegativeValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setRetryAttempts(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryAttemptsAcceptsZero() {
        var settings = new EventLogExporterSettings();
        settings.setRetryAttempts(0);
        assertThat(settings.getRetryAttempts()).isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, -100})
    void retryBaseDelayMsRejectsNegativeValues(long value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setRetryBaseDelayMs(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryBaseDelayMsAcceptsZero() {
        var settings = new EventLogExporterSettings();
        settings.setRetryBaseDelayMs(0);
        assertThat(settings.getRetryBaseDelayMs()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, -100})
    void shutdownGracefulTimeoutRejectsNegativeValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setShutdownGracefulTimeoutSec(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shutdownGracefulTimeoutAcceptsZero() {
        var settings = new EventLogExporterSettings();
        settings.setShutdownGracefulTimeoutSec(0);
        assertThat(settings.getShutdownGracefulTimeoutSec()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, -100})
    void shutdownForceTimeoutRejectsNegativeValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setShutdownForceTimeoutSec(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, 19})
    void idlePauseMsRejectsInvalidValues(long value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setIdlePauseMs(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void idlePauseMsAcceptsMinimumValue() {
        var settings = new EventLogExporterSettings();
        settings.setIdlePauseMs(20);
        assertThat(settings.getIdlePauseMs()).isEqualTo(20);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void referenceResolutionTimeoutRejectsInvalidValues(long value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setReferenceResolutionTimeoutSec(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -100})
    void lgfCacheMaxSizeRejectsInvalidValues(int value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setLgfCacheMaxSize(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lgfCacheMaxSizeAcceptsPositiveValue() {
        var settings = new EventLogExporterSettings();
        settings.setLgfCacheMaxSize(50_000);
        assertThat(settings.getLgfCacheMaxSize()).isEqualTo(50_000);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, -60})
    void lgfCacheTtlSecRejectsInvalidValues(long value) {
        var settings = new EventLogExporterSettings();
        assertThatThrownBy(() -> settings.setLgfCacheTtlSec(value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lgfCacheTtlSecAcceptsPositiveValue() {
        var settings = new EventLogExporterSettings();
        settings.setLgfCacheTtlSec(7_200);
        assertThat(settings.getLgfCacheTtlSec()).isEqualTo(7_200);
    }
}
