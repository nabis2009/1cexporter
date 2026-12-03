package com.onec.log.server.service;

import com.onec.log.server.dto.ExporterRegistrationDto;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Правило принадлежности ключа регистрации — чистая функция, поэтому её граничные случаи
 * проверяются здесь, а не через {@code /stop} с его реестром на диске.
 */
class RegistrationOwnershipTest {

    private static final String CLUSTER = "/opt/cluster";

    @Test
    void keyInsideFolder_belongsToThatFolder() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1|s1", List.of(cluster)))
                .contains(cluster);
    }

    @Test
    void keyFromSiblingFolder_isNotAttributedByStringPrefix() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");

        assertThat(RegistrationOwnership.ownerOf("/opt/cluster-bak/ib1|s1", List.of(cluster)))
                .as("граница каталога: /opt/cluster-bak не лежит в /opt/cluster")
                .isEmpty();
    }

    @Test
    void nestedFolders_theLongestMatchWins_inAnyOrder() {
        ExporterRegistrationDto outer = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto inner = folder("f2", CLUSTER + "/prod", "s1");
        String key = CLUSTER + "/prod/ib1|s1";

        assertThat(RegistrationOwnership.ownerOf(key, List.of(outer, inner))).contains(inner);
        assertThat(RegistrationOwnership.ownerOf(key, List.of(inner, outer))).contains(inner);
    }

    @Test
    void directRegistration_winsOverTheFolderThatContainsIt() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto direct = direct("d1", CLUSTER + "/ib1", "s1");

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1|s1", List.of(cluster, direct)))
                .contains(direct);
    }

    /**
     * #99: одна папка, две регистрации с разными хранилищами — это разные экспортёры, и ключ
     * принадлежит той, к которой привязано его хранилище.
     *
     * <p>Два порядка, потому что правило «только по пути» ошибается ровно в одном из них: при равной
     * длине папок {@code max} оставляет первую, и в порядке «чужая первой» ключ уходит в чужую.
     * Какой порядок достанется в реестре, решают хеши идентификаторов в {@code ConcurrentHashMap}.
     */
    @Test
    void sameFolderTwoStorages_keyBelongsToTheRegistrationBoundToItsStorage_inAnyOrder() {
        ExporterRegistrationDto first = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto second = folder("f2", CLUSTER, "s2");
        String key = CLUSTER + "/ib1|s2";

        assertThat(RegistrationOwnership.ownerOf(key, List.of(first, second))).contains(second);
        assertThat(RegistrationOwnership.ownerOf(key, List.of(second, first))).contains(second);
    }

    @Test
    void directRegistration_ownsOnlyTheKeysOfItsStorages() {
        ExporterRegistrationDto direct = direct("d1", CLUSTER + "/ib1", "s1", "s2");

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1|s2", List.of(direct))).contains(direct);
        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1|s3", List.of(direct)))
                .as("хранилище s3 к регистрации не привязано — ключ на него ей не принадлежит")
                .isEmpty();
    }

    @Test
    void keyOfAStorageTheInnerFolderDoesNotBind_fallsBackToTheOuterFolder() {
        ExporterRegistrationDto outer = folder("f1", CLUSTER, "s1", "s2");
        ExporterRegistrationDto inner = folder("f2", CLUSTER + "/prod", "s1");

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/prod/ib1|s2", List.of(outer, inner)))
                .as("внутренняя папка s2 не экспортирует — этот экспортёр завела внешняя")
                .contains(outer);
    }

    @Test
    void plainPathKey_isMatchedByPath() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1", List.of(cluster))).contains(cluster);
    }

    /**
     * Голый путь в {@code /stop} — область «все экспортёры пути», и её владелец — регистрация по пути.
     * Голый ключ в снимке статуса — один экспортёр без хранилища, а у регистрации с хранилищами таких
     * нет: её экспортёры ключуются композитно.
     */
    @Test
    void plainPathExporter_doesNotBelongToARegistrationWithStorages_thoughItsPathDoes() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto direct = direct("d1", CLUSTER + "/ib2", "s1");

        assertThat(RegistrationOwnership.ownerOfExporter(CLUSTER + "/ib1", List.of(cluster))).isEmpty();
        assertThat(RegistrationOwnership.ownerOfExporter(CLUSTER + "/ib2", List.of(cluster, direct))).isEmpty();
    }

    @Test
    void plainPathExporter_belongsToALegacyDirectRegistrationWithoutStorages() {
        ExporterRegistrationDto legacy = direct("d1", CLUSTER + "/ib1");

        assertThat(RegistrationOwnership.ownerOfExporter(CLUSTER + "/ib1", List.of(legacy))).contains(legacy);
    }

    /** Папка без хранилищ привязки не получает, поэтому голый путь в ней — экспортёр из {@code config.json}. */
    @Test
    void plainPathExporter_doesNotBelongToALegacyFolderWithoutStorages() {
        ExporterRegistrationDto legacy = folder("f1", CLUSTER);

        assertThat(RegistrationOwnership.ownerOf(CLUSTER + "/ib1", List.of(legacy))).contains(legacy);
        assertThat(RegistrationOwnership.ownerOfExporter(CLUSTER + "/ib1", List.of(legacy))).isEmpty();
    }

    @Test
    void compositeExporterKey_isOwnedExactlyAsByOwnerOf() {
        ExporterRegistrationDto outer = folder("f1", CLUSTER, "s1", "s2");
        ExporterRegistrationDto inner = folder("f2", CLUSTER + "/prod", "s1");
        String key = CLUSTER + "/prod/ib1|s2";

        assertThat(RegistrationOwnership.ownerOfExporter(key, List.of(outer, inner)))
                .isEqualTo(RegistrationOwnership.ownerOf(key, List.of(outer, inner)))
                .contains(outer);
    }

    @Test
    void keyWithoutAnyRegistration_hasNoOwner() {
        assertThat(RegistrationOwnership.ownerOf("/opt/from-config-json/ib1|s1", List.of()))
                .isEqualTo(Optional.empty());
    }

    // ── ownersOf (#102) ────────────────────────────────────────────────────────────────────────

    @Test
    void ownersOf_compositeKey_returnsSingleOwnerMatchingOwnerOf() {
        ExporterRegistrationDto first = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto second = folder("f2", CLUSTER, "s2");

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/ib1|s2", List.of(first, second)))
                .containsExactly(second);
        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/ib1|s3", List.of(first, second)))
                .isEmpty();
    }

    @Test
    void ownersOf_plainPathWithTwoFoldersDifferentStorages_returnsBothInAnyOrder() {
        ExporterRegistrationDto first = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto second = folder("f2", CLUSTER, "s2");
        String path = CLUSTER + "/ib1";

        assertThat(RegistrationOwnership.ownersOf(path, List.of(first, second)))
                .containsExactlyInAnyOrder(first, second);
        assertThat(RegistrationOwnership.ownersOf(path, List.of(second, first)))
                .containsExactlyInAnyOrder(first, second);
    }

    @Test
    void ownersOf_plainPathWithDirectAndFolderDifferentStorages_returnsBoth() {
        ExporterRegistrationDto cluster = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto direct = direct("d1", CLUSTER + "/ib1", "s2");

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/ib1", List.of(cluster, direct)))
                .containsExactlyInAnyOrder(cluster, direct);
    }

    @Test
    void ownersOf_plainPathWithNestedFolders_returnsEachRegistrationOwningAStorage() {
        ExporterRegistrationDto outer = folder("f1", CLUSTER, "s1", "s2");
        ExporterRegistrationDto inner = folder("f2", CLUSTER + "/prod", "s1");

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/prod/ib1", List.of(outer, inner)))
                .as("inner владеет s1, outer владеет s2 — обе регистрации в области пути")
                .containsExactlyInAnyOrder(outer, inner);
    }

    @Test
    void ownersOf_plainPathWithNestedFoldersSameStorage_returnsOnlyInner() {
        ExporterRegistrationDto outer = folder("f1", CLUSTER, "s1");
        ExporterRegistrationDto inner = folder("f2", CLUSTER + "/prod", "s1");

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/prod/ib1", List.of(outer, inner)))
                .containsExactly(inner);
    }

    @Test
    void ownersOf_plainPathWithLegacyDirectWithoutStorages_includesIt() {
        ExporterRegistrationDto legacy = direct("d1", CLUSTER + "/ib1");

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/ib1", List.of(legacy)))
                .containsExactly(legacy);
    }

    @Test
    void ownersOf_plainPathWithLegacyFolderWithoutStorages_isEmpty() {
        ExporterRegistrationDto legacy = folder("f1", CLUSTER);

        assertThat(RegistrationOwnership.ownersOf(CLUSTER + "/ib1", List.of(legacy)))
                .isEmpty();
    }

    static ExporterRegistrationDto folder(String id, String folder, String... storageIds) {
        return ExporterRegistrationDto.builder()
                .id(id)
                .type("folder")
                .folder(folder)
                .storageIds(List.of(storageIds))
                .build();
    }

    static ExporterRegistrationDto direct(String id, String path, String... storageIds) {
        return ExporterRegistrationDto.builder()
                .id(id)
                .type("direct")
                .path(path)
                .name("DB")
                .storageIds(List.of(storageIds))
                .build();
    }
}
