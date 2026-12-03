package com.onec.log.server.service;

import com.onec.log.core.exception.ConfigurationException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RegistrationLaunchFailureStoreTest {

    @Test
    void recordFailure_masksCredentialsTracksAttemptsAndDetectsChanges() {
        var store = new RegistrationLaunchFailureStore(
                Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC));

        boolean first = store.recordFailure(
                "folder-1",
                "/mnt/cluster",
                List.of("ch-1"),
                new ConfigurationException("Cannot open smb://user:s3cret@host/share"));
        boolean repeat = store.recordFailure(
                "folder-1",
                "/mnt/cluster",
                List.of("ch-1"),
                new ConfigurationException("Cannot open smb://user:s3cret@host/share"));
        boolean changed = store.recordFailure(
                "folder-1",
                "/mnt/cluster",
                List.of("ch-1"),
                new ConfigurationException("Cluster folder does not exist: /mnt/cluster"));

        assertThat(first).isTrue();
        assertThat(repeat).isFalse();
        assertThat(changed).isTrue();

        var failure = store.findById("folder-1").orElseThrow();
        assertThat(failure.attempts()).isEqualTo(3);
        assertThat(failure.target()).isEqualTo("/mnt/cluster");
        assertThat(failure.storageIds()).containsExactly("ch-1");
        assertThat(failure.maskedReason())
                .contains("Cluster folder does not exist: /mnt/cluster");
        assertThat(store.count()).isEqualTo(1);

        store.clearFailure("folder-1");
        assertThat(store.findById("folder-1")).isEmpty();
        assertThat(store.count()).isZero();
    }

    @Test
    void recordFailure_masksPasswordInReason() {
        var store = new RegistrationLaunchFailureStore();

        store.recordFailure(
                "folder-2",
                "/mnt/cluster",
                List.of("s1"),
                new IllegalStateException("failed with Password=topsecret"));

        var failure = store.findById("folder-2").orElseThrow();
        assertThat(failure.maskedReason())
                .doesNotContain("topsecret")
                .contains("Password=***");
    }

    @Test
    void recordFailure_ignoresNullStorageIdsAndRetainOnlyPrunesRemovedRegistrations() {
        var store = new RegistrationLaunchFailureStore();
        var idsWithNull = new java.util.ArrayList<String>();
        idsWithNull.add("s1");
        idsWithNull.add(null);

        store.recordFailure("folder-a", "/mnt/a", idsWithNull, new IllegalStateException("missing"));
        store.recordFailure("folder-b", "/mnt/b", List.of("s2"), new IllegalStateException("missing"));

        assertThat(store.findById("folder-a").orElseThrow().storageIds()).containsExactly("s1");

        store.retainOnly(java.util.Set.of("folder-a"));
        assertThat(store.findById("folder-a")).isPresent();
        assertThat(store.findById("folder-b")).isEmpty();
    }
}
