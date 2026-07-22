package com.onec.log.server.validation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PathValidator")
class PathValidatorTest {

    @Nested
    @DisplayName("validate()")
    class Validate {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "\t", "\n"})
        @DisplayName("should reject empty or blank paths")
        void shouldRejectEmptyOrBlankPaths(String path) {
            Optional<String> error = PathValidator.validate(path);

            assertThat(error).isPresent();
            assertThat(error.get()).contains("empty");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "/path/../etc/passwd",
                "../sensitive/data",
                "folder/../../../etc",
                "/home/user/logs/../..",
                "~/logs",
                "/home/~user",
        })
        @DisplayName("should reject paths with forbidden sequences (traversal or tilde)")
        void shouldRejectPathsWithForbiddenSequences(String path) {
            Optional<String> error = PathValidator.validate(path);

            assertThat(error).isPresent();
            assertThat(error.get()).contains("forbidden sequence");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "relative/path",
                "logs/data",
                "./current",
        })
        @DisplayName("should reject relative paths")
        void shouldRejectRelativePaths(String path) {
            Optional<String> error = PathValidator.validate(path);

            assertThat(error).isPresent();
            assertThat(error.get()).contains("absolute");
        }

        @Test
        @DisplayName("should accept valid absolute path")
        void shouldAcceptValidAbsolutePath() {
            Optional<String> error = PathValidator.validate("/tmp/logs");

            assertThat(error).isEmpty();
        }

        @Test
        @DisplayName("should accept non-existent path")
        void shouldAcceptNonExistentPath() {
            Optional<String> error = PathValidator.validate("/nonexistent/path/12345");

            assertThat(error).isEmpty();
        }

        @Test
        @DisplayName("should reject path that is a file")
        void shouldRejectPathThatIsFile() {
            Optional<String> error = PathValidator.validate("/etc/passwd");

            assertThat(error).isPresent();
            assertThat(error.get()).containsAnyOf("directory", "symbolic links");
        }
    }

    @Nested
    @DisplayName("validate() as boolean check")
    class IsValid {

        @Test
        @DisplayName("should be empty (valid) for valid path")
        void shouldReturnTrueForValidPath() {
            boolean valid = PathValidator.validate("/tmp/logs").isEmpty();

            assertThat(valid).isTrue();
        }

        @Test
        @DisplayName("should be present (invalid) for invalid path")
        void shouldReturnFalseForInvalidPath() {
            boolean valid = PathValidator.validate("../etc/passwd").isEmpty();

            assertThat(valid).isFalse();
        }
    }
}
