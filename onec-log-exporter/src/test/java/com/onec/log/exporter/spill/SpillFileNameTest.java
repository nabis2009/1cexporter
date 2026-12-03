package com.onec.log.exporter.spill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SpillFileNameTest {

    @Test
    void parse_publishedName() {
        Optional<SpillFileName> parsed = SpillFileName.parse("spill-1711500000000-7.jsonl");

        assertTrue(parsed.isPresent());
        SpillFileName name = parsed.get();
        assertEquals(1711500000000L, name.timestampMillis());
        assertEquals(7L, name.sequence());
        assertFalse(name.released());
        assertFalse(name.temp());
        assertEquals("spill-1711500000000-7.jsonl", name.toFileName());
    }

    @Test
    void parse_releasedName() {
        Optional<SpillFileName> parsed = SpillFileName.parse(Path.of("/tmp/q/spill-1711500000000-42-released.jsonl"));

        assertTrue(parsed.isPresent());
        SpillFileName name = parsed.get();
        assertEquals(1711500000000L, name.timestampMillis());
        assertEquals(42L, name.sequence());
        assertTrue(name.released());
        assertFalse(name.temp());
        assertEquals("spill-1711500000000-42-released.jsonl", name.toFileName());
    }

    @Test
    void parse_tempName() {
        Optional<SpillFileName> parsed = SpillFileName.parse("spill-1711500000000-3.jsonl.tmp");

        assertTrue(parsed.isPresent());
        SpillFileName name = parsed.get();
        assertEquals(1711500000000L, name.timestampMillis());
        assertEquals(3L, name.sequence());
        assertFalse(name.released());
        assertTrue(name.temp());
        assertEquals("spill-1711500000000-3.jsonl.tmp", name.toFileName());
    }

    @Test
    void parse_zeroTimestampAndSequenceAreValid() {
        Optional<SpillFileName> parsed = SpillFileName.parse("spill-0-0.jsonl");

        assertTrue(parsed.isPresent());
        assertEquals(new SpillFileName(0L, 0L, false, false), parsed.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "other-1000-1.jsonl",
            "spill-.jsonl",
            "spill-1000.jsonl",
            "spill-abc-1.jsonl",
            "spill-1000-abc.jsonl",
            "spill--1-1.jsonl",
            "spill-1000--1.jsonl",
            "spill-+1000-1.jsonl",
            "spill-1000-1-extra.jsonl",
            "spill-1000-1-released-released.jsonl",
            "spill-1000-1.txt",
            "spill-1000-1.tmp",
            "spill-99999999999999999999999-1.jsonl",
            "spill-1000-99999999999999999999999.jsonl"
    })
    void parse_rejectsMalformedNames(String raw) {
        assertEquals(Optional.empty(), SpillFileName.parse(raw));
    }

    @Test
    void parse_nullStringAndRootPathReturnEmpty() {
        assertEquals(Optional.empty(), SpillFileName.parse((String) null));
        assertEquals(Optional.empty(), SpillFileName.parse(Path.of("/")));
    }

    @Test
    void transformationsPreserveFieldsAndRoundTrip() {
        SpillFileName base = SpillFileName.published(1711500000000L, 7L);

        assertEquals("spill-1711500000000-7.jsonl", base.toFileName());
        assertEquals("spill-1711500000000-7.jsonl.tmp", base.asTemp().toFileName());
        SpillFileName released = base.asReleased();
        assertEquals("spill-1711500000000-7-released.jsonl", released.toFileName());
        assertSame(released, released.asReleased());
        assertEquals("spill-1711500000000-10-released.jsonl",
                released.withSequenceShifted(3).toFileName());
    }

    @Test
    void constructorAndShiftValidateNonNegativeAndOverflow() {
        assertThrows(IllegalArgumentException.class, () -> new SpillFileName(-1, 0, false, false));
        assertThrows(IllegalArgumentException.class, () -> new SpillFileName(0, -1, false, false));

        SpillFileName base = SpillFileName.published(1000L, 2L);
        assertThrows(IllegalArgumentException.class, () -> base.withSequenceShifted(-3));

        SpillFileName max = SpillFileName.published(1000L, Long.MAX_VALUE);
        assertThrows(ArithmeticException.class, () -> max.withSequenceShifted(1));
    }

    @Test
    void globMatchersMatchExpectedSuffixes() {
        assertTrue(SpillFileName.matchesSpillGlob(Path.of("spill-1000-1.jsonl")));
        assertTrue(SpillFileName.matchesSpillGlob(Path.of("spill-1000-1-released.jsonl")));
        assertFalse(SpillFileName.matchesSpillGlob(Path.of("spill-1000-1.jsonl.tmp")));
        assertFalse(SpillFileName.matchesSpillGlob(Path.of("/")));

        assertTrue(SpillFileName.matchesTempGlob(Path.of("spill-1000-1.jsonl.tmp")));
        assertFalse(SpillFileName.matchesTempGlob(Path.of("spill-1000-1.jsonl")));
        assertFalse(SpillFileName.matchesTempGlob(Path.of("/")));
    }
}
