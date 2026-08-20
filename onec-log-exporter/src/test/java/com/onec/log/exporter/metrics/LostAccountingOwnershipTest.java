package com.onec.log.exporter.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Executable form of the outcome-ownership invariant: only {@code EventLogExporter} and
 * {@code FallbackEventLogWriter} may increment {@code events.lost}.
 *
 * <p>Storages that account losses themselves double-count — the exception they raise is retriable,
 * so the batch is usually spilled and replayed rather than lost (issues #5, #7). The rule is easy to
 * violate again by reflex, and a note in a review checklist does not survive; this test does.
 *
 * <p>Scope: {@code onec-log-exporter} only. The invariant is wider — no module outside these two
 * classes may account losses — but today {@code ExportMetrics} has no callers elsewhere, so walking
 * this module's sources is enough and keeps the test free of cross-module path assumptions.
 *
 * <p>Matches <em>calls</em>, not text: comments are stripped first and javadoc references of the
 * form {@code {@link ExportMetrics#recordLostItems}} are excluded, because the ownership contract is
 * itself documented in the storages that must not call it.
 */
class LostAccountingOwnershipTest {

    private static final Path SOURCE_ROOT = Path.of("src", "main", "java");

    /** Files permitted to call {@code recordLostItems}, by path suffix. */
    private static final Set<String> OWNERS = Set.of(
            "com/onec/log/exporter/EventLogExporter.java",
            "com/onec/log/exporter/spill/FallbackEventLogWriter.java",
            "com/onec/log/exporter/metrics/ExportMetrics.java");

    /** A call, not a javadoc reference: {@code #recordLostItems} in {@code @link} is excluded. */
    private static final Pattern CALL = Pattern.compile("(?<!#)\\brecordLostItems\\s*\\(");

    private static final Pattern BLOCK_COMMENT = Pattern.compile("(?s)/\\*.*?\\*/");
    private static final Pattern LINE_COMMENT = Pattern.compile("//[^\\n]*");

    @Test
    @DisplayName("Only the exporter and the spill decorator may account lost items")
    void onlyOwnersCallRecordLostItems() throws IOException {
        assertTrue(Files.isDirectory(SOURCE_ROOT),
                "source root " + SOURCE_ROOT.toAbsolutePath() + " not found — the test would pass "
                        + "vacuously if the module layout changed");

        List<Path> violations;
        try (Stream<Path> sources = Files.walk(SOURCE_ROOT)) {
            violations = sources
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !isOwner(p))
                    .filter(LostAccountingOwnershipTest::callsRecordLostItems)
                    .toList();
        }

        assertTrue(violations.isEmpty(),
                "events.lost must be owned by EventLogExporter and FallbackEventLogWriter only, "
                        + "but these files call recordLostItems: " + violations
                        + ". A storage that accounts its own failure double-counts: the batch it "
                        + "reports as lost is usually spilled and replayed.");
    }

    /**
     * Guards the guard. A detector that silently stops matching turns this suite evergreen, so the
     * fixtures below pin both directions: a real call must be found, a documented mention must not.
     */
    @Test
    @DisplayName("The detector matches calls and ignores documentation")
    void detectorDistinguishesCallsFromDocumentation() {
        assertTrue(hasCall("        metrics.recordLostItems(destination, count);"),
                "a plain call must be detected");
        assertTrue(hasCall("if (m != null) m.recordLostItems( destination, name, count );"),
                "whitespace before the argument list must not hide a call");

        assertFalse(hasCall(" * Distinct from {@link ExportMetrics#recordLostItems(String, int)}."),
                "a javadoc reference is documentation, not a call");
        assertFalse(hasCall("        // metrics.recordLostItems(destination, count);"),
                "a commented-out call is not a call");
        assertFalse(hasCall("/* the storage never calls recordLostItems(...) itself */"),
                "a block comment is not a call");

        assertEquals(3, OWNERS.size(), "the owner allowlist must stay minimal");
    }

    private static boolean isOwner(Path file) {
        String normalized = file.toString().replace(file.getFileSystem().getSeparator(), "/");
        return OWNERS.stream().anyMatch(normalized::endsWith);
    }

    private static boolean callsRecordLostItems(Path file) {
        try {
            return hasCall(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + file, e);
        }
    }

    private static boolean hasCall(String source) {
        String code = LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(source).replaceAll(" "))
                .replaceAll(" ");
        return CALL.matcher(code).find();
    }
}
