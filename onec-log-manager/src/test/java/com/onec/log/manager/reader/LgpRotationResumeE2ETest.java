package com.onec.log.manager.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogExporterSettings;
import com.onec.log.model.EventLogItem;
import com.onec.log.model.EventLogPosition;
import com.onec.log.testkit.MockLogFileGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resume across a .lgp rotation that happened during a storage outage (Track A, item 8.7.2 / A5).
 *
 * <p>RPO=0 depends on the reader being able to resume from the (held) cursor position even after 1C has
 * rotated the active .lgp file while the storage was unavailable. This drives the production resume path
 * ({@link EventLogReaderAdapter} → {@link EventLogFileReader}): a first reader stops mid-file-1 and the
 * last item's coordinates become the cursor; a fresh reader resuming from that cursor must read the
 * <em>rest</em> of file 1 and then roll over into the rotated file 2 — losing nothing and re-reading
 * nothing already consumed.
 *
 * <p>Pairs with {@code RpoClickHouseE2ETest} (which proves the cursor is held during the outage): together
 * they show held-cursor + correct rotation-aware resume = no permanent loss.
 */
class LgpRotationResumeE2ETest {

    private static final CancellationToken NO_CANCEL = () -> false;

    @TempDir
    Path tempDir;

    private EventLogExporterSettings settings;

    @BeforeEach
    void setUp() throws IOException {
        MockLogFileGenerator.generateLgfFile(tempDir.resolve("1Cv8.lgf"));
        settings = new EventLogExporterSettings();
        settings.setLogFolder(tempDir.toString());
        settings.setLoadArchive(true); // archive mode → reader returns null at end instead of waiting
        settings.setReadingTimeout(1);
        settings.setReferenceResolutionTimeoutSec(5);
        settings.setTimeZone(ZoneId.systemDefault());
    }

    @Test
    void resumesAcrossRotationByFileNameAndOffsetWithoutLossOrDuplication() throws IOException {
        Path file1 = tempDir.resolve("00000001.lgp");
        Path file2 = tempDir.resolve("00000002.lgp");
        MockLogFileGenerator.generateLgpFile(file1, 3); // events with ids 1,2,3
        MockLogFileGenerator.generateLgpFile(file2, 2); // events with ids 4,5 (id counter continues)
        // Deterministic processing order by lastModified (file2 is the rotated, newer file).
        assertTrue(file1.toFile().setLastModified(1000L));
        assertTrue(file2.toFile().setLastModified(2000L));

        // Run 1 — read the first two events from file 1, then "crash". The 2nd item is the held cursor.
        List<Long> firstRunIds = new ArrayList<>();
        EventLogPosition cursor;
        try (EventLogReaderAdapter reader = new EventLogReaderAdapter(settings, null)) {
            EventLogItem first = reader.readNextEventLogItem(NO_CANCEL);
            EventLogItem second = reader.readNextEventLogItem(NO_CANCEL);
            firstRunIds.add(first.getId());
            firstRunIds.add(second.getId());
            assertEquals(file1.getFileName().toString(), second.getFileName(),
                    "first run must still be inside file 1");
            cursor = new EventLogPosition(second.getFileName(), second.getEndPosition(),
                    second.getLgfEndPosition(), second.getId());
        }

        // Run 2 — resume from the held cursor. Rotation already happened (file 2 exists); the reader must
        // finish file 1 and roll into file 2.
        List<Long> resumedIds = new ArrayList<>();
        List<String> resumedFiles = new ArrayList<>();
        try (EventLogReaderAdapter reader = new EventLogReaderAdapter(settings, cursor)) {
            EventLogItem item;
            while ((item = reader.readNextEventLogItem(NO_CANCEL)) != null) {
                resumedIds.add(item.getId());
                resumedFiles.add(item.getFileName());
            }
        }

        // No re-read of already-consumed events, no loss of the file-1 tail or the rotated file 2.
        assertEquals(List.of(3L, 4L, 5L), resumedIds,
                "resume must read the file-1 tail (id 3) then the rotated file 2 (ids 4,5)");
        assertEquals(file1.getFileName().toString(), resumedFiles.get(0),
                "id 3 is the remaining tail of file 1");
        assertEquals(file2.getFileName().toString(), resumedFiles.get(1),
                "id 4 begins the rotated file 2");

        Set<Long> all = new HashSet<>(firstRunIds);
        all.addAll(resumedIds);
        assertEquals(Set.of(1L, 2L, 3L, 4L, 5L), all, "every event read exactly once across the rotation");
        assertEquals(5, firstRunIds.size() + resumedIds.size(), "no duplicates across runs");
    }
}
