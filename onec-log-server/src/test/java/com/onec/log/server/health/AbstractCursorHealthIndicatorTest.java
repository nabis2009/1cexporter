package com.onec.log.server.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AbstractCursorHealthIndicator")
class AbstractCursorHealthIndicatorTest {

    @Nested
    @DisplayName("resolveCursorDirectory")
    class ResolveCursorDirectoryTest {

        @Test
        @DisplayName("should return configured path when non-blank")
        void shouldReturnConfiguredPath() {
            Path result = AbstractCursorHealthIndicator.resolveCursorDirectory("/var/lib/cursors");

            assertThat(result).hasToString("/var/lib/cursors");
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "   ")
        @DisplayName("should return temp dir when path is null, empty or blank")
        void shouldReturnTempDirWhenNullEmptyOrBlank(String cursorPath) {
            Path result = AbstractCursorHealthIndicator.resolveCursorDirectory(cursorPath);

            assertThat(result).isEqualTo(Path.of(System.getProperty("java.io.tmpdir")));
        }
    }

    @Nested
    @DisplayName("Constructor validation")
    class ConstructorValidation {

        @Test
        @DisplayName("should reject null cursorDirectory")
        void shouldRejectNullDirectory() {
            assertThatThrownBy(() -> new TestCursorHealthIndicator(null, "Test"))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("cursorDirectory must not be null");
        }

        @Test
        @DisplayName("should reject null storageName")
        void shouldRejectNullStorageName() {
            Path dir = Path.of("/tmp");
            assertThatThrownBy(() -> new TestCursorHealthIndicator(dir, null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("storageName must not be null");
        }
    }

    private static class TestCursorHealthIndicator extends AbstractCursorHealthIndicator {
        TestCursorHealthIndicator(Path cursorDirectory, String storageName) {
            super(cursorDirectory, storageName);
        }
    }
}
