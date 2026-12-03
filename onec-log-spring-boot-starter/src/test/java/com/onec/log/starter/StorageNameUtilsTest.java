package com.onec.log.starter;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorageNameUtilsTest {

    @Nested
    class Sanitize {

        @Test
        void alphanumericUnchanged() {
            assertThat(StorageNameUtils.sanitize("myDatabase123")).isEqualTo("myDatabase123");
        }

        @Test
        void hyphensAndUnderscoresPreserved() {
            assertThat(StorageNameUtils.sanitize("my-db_name")).isEqualTo("my-db_name");
        }

        @Test
        void dotsAndSlashesReplaced() {
            assertThat(StorageNameUtils.sanitize("path/to.db")).isEqualTo("path_to_db");
        }

        @Test
        void unicodeCharactersReplaced() {
            assertThat(StorageNameUtils.sanitize("база-данных")).isEqualTo("____-______");
        }

        @Test
        void emptyStringUnchanged() {
            assertThat(StorageNameUtils.sanitize("")).isEmpty();
        }

        @Test
        void nullThrowsNpe() {
            assertThatThrownBy(() -> StorageNameUtils.sanitize(null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("name must not be null");
        }
    }

    @Nested
    class ResolveCursorFilePath {

        @Test
        void withConfiguredDirectory() {
            Path result = StorageNameUtils.resolveCursorFilePath("/var/cursors", "loki", "mydb");
            assertThat(result).isEqualTo(Paths.get("/var/cursors", "mydb-cursor.json"));
        }

        @Test
        void withNullDirectoryUsesTempDir() {
            Path result = StorageNameUtils.resolveCursorFilePath(null, "loki", "mydb");
            assertThat(result).isEqualTo(
                    Paths.get(System.getProperty("java.io.tmpdir"), "loki-cursor-mydb.json"));
        }

        @Test
        void withBlankDirectoryUsesTempDir() {
            Path result = StorageNameUtils.resolveCursorFilePath("  ", "alloy", "mydb");
            assertThat(result).isEqualTo(
                    Paths.get(System.getProperty("java.io.tmpdir"), "alloy-cursor-mydb.json"));
        }

        @Test
        void sanitizesDatabaseName() {
            Path result = StorageNameUtils.resolveCursorFilePath("/var/cursors", "logstash", "my/db.name");
            assertThat(result).isEqualTo(Paths.get("/var/cursors", "my_db_name-cursor.json"));
        }

        @Test
        void differentPrefixes() {
            Path loki = StorageNameUtils.resolveCursorFilePath(null, "loki", "db");
            Path alloy = StorageNameUtils.resolveCursorFilePath(null, "alloy", "db");
            Path logstash = StorageNameUtils.resolveCursorFilePath(null, "logstash", "db");

            assertThat(loki.getFileName()).hasToString("loki-cursor-db.json");
            assertThat(alloy.getFileName()).hasToString("alloy-cursor-db.json");
            assertThat(logstash.getFileName()).hasToString("logstash-cursor-db.json");
        }

        @Test
        void nullStoragePrefixThrowsNpe() {
            assertThatThrownBy(() -> StorageNameUtils.resolveCursorFilePath("/dir", null, "db"))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("storagePrefix must not be null");
        }

        @Test
        void nullDatabaseNameThrowsNpe() {
            assertThatThrownBy(() -> StorageNameUtils.resolveCursorFilePath("/dir", "loki", null))
                    .isInstanceOf(NullPointerException.class)
                    .hasMessage("databaseName must not be null");
        }
    }

    // --- 2.4→2.5 upgrade (U2): legacy storageId-named cursor file is migrated once to the new
    // storageQualifier-named path so file-cursor backends (Loki/Alloy/VL/File/Logstash) resume from the
    // saved position instead of re-reading the whole event log. Kept as top-level @Test (not @Nested):
    // on JDK 25 nested classes execute but are not reported by surefire locally.

    @Test
    void migration_migratesLegacyStorageIdFileToQualifierNameAsCopy() throws Exception {
        String prefix = "loki";
        String db = "migdb-" + UUID.randomUUID().toString().substring(0, 8);
        String storageId = "stor1";
        String qualifier = "qual0123456789ab";
        Path legacy = StorageNameUtils.resolveCursorFilePath(null, prefix, db, storageId);
        Path target = StorageNameUtils.resolveCursorFilePath(null, prefix, db, qualifier);
        String content = "{\"fileName\":\"00000001.lgp\",\"endPosition\":4242}";
        try {
            Files.writeString(legacy, content);

            Path resolved = StorageNameUtils.resolveCursorFilePathWithMigration(
                    null, prefix, db, storageId, qualifier);

            assertThat(resolved).isEqualTo(target);
            assertThat(target).exists();
            assertThat(Files.readString(target)).isEqualTo(content);
            assertThat(legacy).exists(); // copy, not move — both new exporters may resume
        } finally {
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void migration_isIdempotentAndNeverOverwritesAnExistingTarget() throws Exception {
        String prefix = "file";
        String db = "migdb-" + UUID.randomUUID().toString().substring(0, 8);
        String storageId = "stor1";
        String qualifier = "qualfedcba987654";
        Path legacy = StorageNameUtils.resolveCursorFilePath(null, prefix, db, storageId);
        Path target = StorageNameUtils.resolveCursorFilePath(null, prefix, db, qualifier);
        try {
            Files.writeString(legacy, "legacy-position");
            Files.writeString(target, "already-migrated-position");

            StorageNameUtils.resolveCursorFilePathWithMigration(null, prefix, db, storageId, qualifier);
            StorageNameUtils.resolveCursorFilePathWithMigration(null, prefix, db, storageId, qualifier);

            // Existing target must NOT be clobbered by the legacy content.
            assertThat(Files.readString(target)).isEqualTo("already-migrated-position");
        } finally {
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void migration_noQualifierFallsBackToLegacyNamingWithoutMigration() throws Exception {
        String prefix = "alloy";
        String db = "migdb-" + UUID.randomUUID().toString().substring(0, 8);
        String storageId = "stor1";
        Path legacy = StorageNameUtils.resolveCursorFilePath(null, prefix, db, storageId);
        try {
            Files.writeString(legacy, "legacy-position");

            Path resolvedNull = StorageNameUtils.resolveCursorFilePathWithMigration(
                    null, prefix, db, storageId, null);
            Path resolvedBlank = StorageNameUtils.resolveCursorFilePathWithMigration(
                    null, prefix, db, storageId, "  ");

            assertThat(resolvedNull).isEqualTo(legacy);
            assertThat(resolvedBlank).isEqualTo(legacy);
        } finally {
            Files.deleteIfExists(legacy);
        }
    }

    @Test
    void migration_honorsConfiguredCursorDirInsteadOfTempDir() throws Exception {
        String prefix = "logstash";
        String db = "migdb-" + UUID.randomUUID().toString().substring(0, 8);
        String storageId = "stor1";
        String qualifier = "qualaaaa1111bbbb";
        Path cursorDir = Files.createTempDirectory("onec-cursor-");
        Path legacy = StorageNameUtils.resolveCursorFilePath(cursorDir.toString(), prefix, db, storageId);
        Path target = StorageNameUtils.resolveCursorFilePath(cursorDir.toString(), prefix, db, qualifier);
        try {
            Files.writeString(legacy, "legacy-position");

            Path resolved = StorageNameUtils.resolveCursorFilePathWithMigration(
                    cursorDir.toString(), prefix, db, storageId, qualifier);

            // Cursor lands under the configured directory (not java.io.tmpdir) and the legacy
            // file is migrated within it — the dynamic-factory regression this guards against.
            assertThat(resolved).isEqualTo(target);
            assertThat(resolved).hasParentRaw(cursorDir);
            assertThat(Files.readString(target)).isEqualTo("legacy-position");
        } finally {
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(target);
            Files.deleteIfExists(cursorDir);
        }
    }

    @Test
    void migration_noLegacyFileLeavesTargetAbsentSoSourceIsReReadFromScratch() throws Exception {
        String prefix = "victorialogs";
        String db = "migdb-" + UUID.randomUUID().toString().substring(0, 8);
        String storageId = "stor1";
        String qualifier = "qual0000ffff0000";
        Path target = StorageNameUtils.resolveCursorFilePath(null, prefix, db, qualifier);
        try {
            Path resolved = StorageNameUtils.resolveCursorFilePathWithMigration(
                    null, prefix, db, storageId, qualifier);

            assertThat(resolved).isEqualTo(target);
            assertThat(target).doesNotExist(); // nothing to migrate → exporter re-reads from source
        } finally {
            Files.deleteIfExists(target);
        }
    }

    // --- 2.9: изоляция каталога спилла по storageQualifier (#53). Как и блок выше, top-level @Test:
    // на JDK 25 вложенные классы surefire локально не отчитывает.

    private static final String DEST = "clickhouse";
    private static final String QUALIFIER = "a1b2c3d4e5f60718";

    @TempDir
    Path spillBase;

    private Path legacyDir(String db) {
        return spillBase.resolve(DEST).resolve(StorageNameUtils.sanitize(db));
    }

    private static void writeSpillFile(Path dir, String name, String content) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), content);
    }

    @Test
    void spillDirectory_appendsQualifierAsSuffixAtDepthTwo() {
        Path target = StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "my.db", QUALIFIER);

        assertThat(target).isEqualTo(spillBase.resolve(DEST).resolve("my_db-" + QUALIFIER));
        assertThat(spillBase.relativize(target).getNameCount())
                .describedAs("глубина обязана остаться 2 — на неё завязан обход SpillBufferHealthIndicator")
                .isEqualTo(2);
    }

    @Test
    void spillDirectory_nullAndBlankQualifierBothResolveToTheSentinel() {
        Path expected = spillBase.resolve(DEST).resolve("db-_none");

        assertThat(StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db", null)).isEqualTo(expected);
        assertThat(StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db", "  ")).isEqualTo(expected);
        assertThat(expected)
                .describedAs("сентинел не должен совпадать с легаси-каталогом — иначе он и цель записи, и источник миграции")
                .isNotEqualTo(legacyDir("db"));
    }

    /**
     * Пинит инварианту, на которой держится отсутствие проверки {@code legacy.equals(target)}:
     * цель всегда несёт суффикс. Краснеет от мутации «не добавлять суффикс при пустом квалификаторе».
     */
    @Test
    void spillDirectory_targetAlwaysCarriesSuffixSoLegacyCanNeverBeTheTarget() {
        for (String qualifier : new String[] {null, "", "   ", QUALIFIER}) {
            assertThat(StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db", qualifier))
                    .describedAs("qualifier=%s", qualifier)
                    .isNotEqualTo(legacyDir("db"));
        }
    }

    @Test
    void spillDirectory_sanitizesQualifierSoItCannotEscapeTheBase() {
        Path target = StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db", "../../evil");

        assertThat(target.normalize().startsWith(spillBase.resolve(DEST)))
                .describedAs("санитизация обязана удержать путь под корнем спилла: %s", target)
                .isTrue();
    }

    @Test
    void spillDirectory_databasesThatSanitizeToTheSameNameStillGetDistinctDirectories() {
        Path first = StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db:1", QUALIFIER);
        Path second = StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db 1", "f0e9d8c7b6a51423");

        assertThat(StorageNameUtils.sanitize("db:1")).isEqualTo(StorageNameUtils.sanitize("db 1"));
        assertThat(first)
                .describedAs("до 2.9 обе БД делили каталог db_1 и один буфер")
                .isNotEqualTo(second);
    }

    @Test
    void spillMigration_movesLegacyFilesIntoTheQualifiedDirectory() throws Exception {
        writeSpillFile(legacyDir("db"), "spill-1000-7.jsonl", "payload");

        Path target = StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", QUALIFIER);

        assertThat(target.resolve("spill-1000-7.jsonl")).exists().hasContent("payload");
        assertThat(legacyDir("db").resolve("spill-1000-7.jsonl"))
                .describedAs("перенос, а не копия: копия дала бы гарантированные дубли при реплее")
                .doesNotExist();
    }

    @Test
    void spillMigration_unqualifiedTargetAlsoAdoptsTheLegacyDirectory() throws Exception {
        writeSpillFile(legacyDir("db"), "spill-1000-7.jsonl", "payload");

        Path target = StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", null);

        assertThat(target).isEqualTo(spillBase.resolve(DEST).resolve("db-_none"));
        assertThat(target.resolve("spill-1000-7.jsonl"))
                .describedAs("иначе файлы неквалифицированного экспортёра осиротели бы при апгрейде")
                .exists();
    }

    @Test
    void spillMigration_renamesOnNameCollisionAndKeepsTheTimestamp() throws Exception {
        Path target = StorageNameUtils.resolveSpillDirectory(spillBase, DEST, "db", QUALIFIER);
        writeSpillFile(target, "spill-1000-7.jsonl", "already-there");
        writeSpillFile(legacyDir("db"), "spill-1000-7.jsonl", "adopted");

        StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", QUALIFIER);

        assertThat(target.resolve("spill-1000-7.jsonl")).hasContent("already-there");
        assertThat(target.resolve("spill-1000-8.jsonl"))
                .describedAs("метка времени сохранена — TTL считается из имени")
                .exists().hasContent("adopted");
        try (var entries = Files.list(legacyDir("db"))) {
            assertThat(entries.toList())
                    .describedAs("оставленный файл никто и никогда бы не подобрал, а в размере буфера он бы числился")
                    .isEmpty();
        }
    }

    @Test
    void spillMigration_leavesTempFilesAndNonRegularEntriesBehind() throws Exception {
        Path legacy = legacyDir("db");
        writeSpillFile(legacy, "spill-1000-7.jsonl.tmp", "half-written");
        Files.createDirectories(legacy.resolve("spill-2000-2.jsonl"));

        Path target = StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", QUALIFIER);

        assertThat(legacy.resolve("spill-1000-7.jsonl.tmp")).exists();
        assertThat(legacy.resolve("spill-2000-2.jsonl")).isDirectory();
        assertThat(target).doesNotExist();
    }

    @Test
    void spillMigration_doesNotCreateTheTargetWhenTheLegacyDirIsEmptyOrAbsent() throws Exception {
        Path absent = StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", QUALIFIER);
        assertThat(absent).doesNotExist();

        Files.createDirectories(legacyDir("db"));
        Path empty = StorageNameUtils.resolveSpillDirectoryWithMigration(spillBase, DEST, "db", QUALIFIER);

        assertThat(empty)
                .describedAs("каталог создаёт writer лениво под своим локом; пустые каталоги здесь — мусор в дереве")
                .doesNotExist();
    }
}
