package com.onec.log.starter.validation;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SafePathValidatorTest {

    private static Validator validator;

    @BeforeAll
    static void setUpValidator() {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            validator = factory.getValidator();
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "  ", "\t",
            "storages.json",
            "config/storages.json",
            "/opt/app/storages.json",
            "/var/lib/1cexporter/data.json",
            "data/config/storages.json",
            "relative/path/file.txt",
            "./current-dir-file.json",
            "data/subdir/../file.json",
            "a/b/../b/file.txt"
    })
    void validPathsShouldPass(String path) {
        var bean = new PathBean(path);
        Set<ConstraintViolation<PathBean>> violations = validator.validate(bean);
        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "../../etc/passwd",
            "../secret.json",
            "data/../../../etc/shadow",
            "some/../../outside",
            "a/b/c/../../../..",
            "../",
            "..",
            "test\0file.json",
            "path/\0/traversal"
    })
    void pathTraversalShouldFail(String path) {
        var bean = new PathBean(path);
        Set<ConstraintViolation<PathBean>> violations = validator.validate(bean);
        assertThat(violations).hasSize(1);
        assertThat(violations.iterator().next().getMessage())
                .contains("path traversal");
    }

    record PathBean(@SafePath String path) {}

    record ReadablePathBean(@SafePath(checkReadable = true) String path) {}

    record WritablePathBean(@SafePath(checkWritable = true) String path) {}

    record SymlinkPathBean(@SafePath(resolveSymlinks = true) String path) {}

    @Test
    void checkReadable_shouldPassForExistingFile(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("cfg.json");
        Files.writeString(file, "{}");

        Set<ConstraintViolation<ReadablePathBean>> v = validator.validate(new ReadablePathBean(file.toString()));
        assertThat(v).isEmpty();
    }

    @Test
    void checkReadable_shouldFailForMissingFile(@TempDir Path tmp) {
        Path missing = tmp.resolve("missing.json");

        Set<ConstraintViolation<ReadablePathBean>> v = validator.validate(new ReadablePathBean(missing.toString()));
        assertThat(v).hasSize(1);
    }

    @Test
    void checkWritable_shouldPassForWritableDir(@TempDir Path tmp) {
        Set<ConstraintViolation<WritablePathBean>> v = validator.validate(new WritablePathBean(tmp.toString()));
        assertThat(v).isEmpty();
    }

    @Test
    void resolveSymlinks_shouldNotFailForMissingPaths(@TempDir Path tmp) {
        Path missing = tmp.resolve("still-missing.json");
        Set<ConstraintViolation<SymlinkPathBean>> v = validator.validate(new SymlinkPathBean(missing.toString()));
        // resolveSymlinks alone does not require existence
        assertThat(v).isEmpty();
    }

    /**
     * TOCTOU-safe: if a path vanishes between normalization and the POSIX
     * permission check, validation must still succeed without throwing.
     * The world-readable warning is best-effort and may be silently skipped.
     */
    @Test
    void shouldBeToctouSafe_whenPathVanishesDuringValidation(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("ephemeral.json");
        Files.writeString(file, "{}");
        Files.delete(file);  // file no longer exists by the time validator runs

        Set<ConstraintViolation<PathBean>> v = validator.validate(new PathBean(file.toString()));
        assertThat(v).isEmpty();
    }
}
