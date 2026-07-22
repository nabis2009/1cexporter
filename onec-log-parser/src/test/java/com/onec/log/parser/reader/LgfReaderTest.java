package com.onec.log.parser.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.model.ObjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class LgfReaderTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldReadLgfContent() throws Exception {
        Path lgfPath = tempDir.resolve("1Cv8.lgf");
        String lgfContent = """
            {"1","user-uuid-1","User1","1"},
            {"2","Computer1","1"},
            {"3","App1","1"},
            {"4","Event1","1"},
            {"5","meta-uuid-1","Metadata1","1"},
            {"6","Server1","1"},
            {"7","MainPort1","1"},
            {"8","AddPort1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        try (LgfReader reader = new LgfReader(lgfPath.toString())) {
            // Test User (Type 1)
            var user = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user.value()).isEqualTo("User1");
            assertThat(user.uuid()).isEqualTo("user-uuid-1");

            // Test Computer (Type 2)
            var computer = reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            assertThat(computer).isEqualTo("Computer1");
        }
    }

    @Test
    void shouldHandleCacheEvictionAndReread() throws Exception {
        Path lgfPath = tempDir.resolve("eviction.lgf");
        String lgfContent = """
            {"1","uuid-1","User1","1"},
            {"2","Computer1","1"},
            {"3","App1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        // Max size 1 to force eviction
        try (LgfReader reader = new LgfReader(lgfPath.toString(), 1, java.time.Duration.ofHours(1))) {
            // Read User (Type 1) - Cache: [User]
            var user = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user.value()).isEqualTo("User1");

            // Read Computer (Type 2) - Cache: [Computer] (User evicted)
            var computer = reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            assertThat(computer).isEqualTo("Computer1");

            // Read User again - Should trigger re-read from start
            var user2 = reader.getReferencedObjectValue(ObjectType.USERS, 1, CancellationToken.NONE);
            assertThat(user2.value()).isEqualTo("User1");
        }
    }

    @Test
    void closeShouldReleaseFileResources() throws Exception {
        Path lgfPath = tempDir.resolve("close-test.lgf");
        String lgfContent = """
            {"1","uuid-1","User1","1"},
            {"2","Computer1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        LgfReader reader = new LgfReader(lgfPath.toString());
        reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
        reader.close();

        try (FileChannel channel = FileChannel.open(lgfPath, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock();
            assertThat(lock).as("File should be unlocked after close()").isNotNull();
            lock.release();
        }
    }

    @Test
    void closeCalledMultipleTimesShouldNotThrow() throws Exception {
        Path lgfPath = tempDir.resolve("multi-close.lgf");
        String lgfContent = """
            {"2","Computer1","1"}
            """;
        Files.writeString(lgfPath, lgfContent);

        LgfReader reader = new LgfReader(lgfPath.toString());
        reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);

        assertThatCode(() -> {
            reader.close();
            reader.close();
            reader.close();
        }).doesNotThrowAnyException();
    }

    @Test
    void closeBeforeAnyReadShouldNotThrow() throws Exception {
        Path lgfPath = tempDir.resolve("close-early.lgf");
        Files.writeString(lgfPath, "");

        LgfReader reader = new LgfReader(lgfPath.toString());

        assertThatCode(reader::close).doesNotThrowAnyException();
    }
}
