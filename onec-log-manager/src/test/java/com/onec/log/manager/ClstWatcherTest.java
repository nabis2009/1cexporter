package com.onec.log.manager;

import com.onec.log.core.exception.LogFileNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClstWatcherTest {

    @TempDir
    Path tempDir;

    private Path lstFile;
    private List<TemplateItem> templates;

    @BeforeEach
    void setUp() {
        lstFile = tempDir.resolve("1CV8Clst.lst");
        templates = new ArrayList<>();
        templates.add(new TemplateItem(".*", "[IBNAME]"));
    }

    @Test
    void testConstructor_FileNotExists_ThrowsException() {
        String folderPath = tempDir.toString();
        assertThrows(LogFileNotFoundException.class, () -> new ClstWatcher(folderPath, templates));
    }

    @Test
    void testConstructor_ValidFile_InitializesCorrectly() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            assertNotNull(watcher.getInfoBases());
            assertEquals(1, watcher.getInfoBases().size());
            String expectedPath = tempDir.resolve("uuid1").toString();
            assertTrue(watcher.getInfoBases().containsKey(expectedPath));
            assertEquals("DB1", watcher.getInfoBases().get(expectedPath).name());
        }
    }

    @Test
    void testWatcher_DetectsChanges_AndFiresEvents() throws Exception {
        Files.writeString(lstFile, "{0,0,{1,{\"uuid1\",0,0,0,0,\"DB1\"}}}");

        try (ClstWatcher watcher = new ClstWatcher(tempDir.toString(), templates)) {
            ClstWatcher.InfoBaseAddedHandler addedHandler = mock(ClstWatcher.InfoBaseAddedHandler.class);
            ClstWatcher.InfoBaseDeletedHandler deletedHandler = mock(ClstWatcher.InfoBaseDeletedHandler.class);
            watcher.addInfoBaseAddedListener(addedHandler);
            watcher.addInfoBaseDeletedListener(deletedHandler);

            // Update file: DB1 removed, DB2 added
            Files.writeString(lstFile, "{0,0,{1,{\"uuid2\",0,0,0,0,\"DB2\"}}}");

            // Wait for watcher (up to 5 seconds)
            String expectedAddedPath = tempDir.resolve("uuid2").toString();
            await().atMost(5, SECONDS).until(() -> watcher.getInfoBases().containsKey(expectedAddedPath));

            verify(addedHandler, atLeastOnce()).handle(expectedAddedPath, "DB2", "DB2");
            verify(deletedHandler, atLeastOnce()).handle(tempDir.resolve("uuid1").toString(), "DB1", "DB1");
        }
    }
}
