package com.onec.log.core.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class ReleasableResourceTest {

    @Test
    void closeClosesResource() throws Exception {
        var closed = new AtomicBoolean(false);
        AutoCloseable resource = () -> closed.set(true);

        try (var holder = new ReleasableResource<>(resource)) {
            assertThat(holder.get()).isSameAs(resource);
        }
        assertThat(closed).isTrue();
    }

    @Test
    void releasePreventsClosure() throws Exception {
        var closed = new AtomicBoolean(false);
        AutoCloseable resource = () -> closed.set(true);

        AutoCloseable released;
        try (var holder = new ReleasableResource<>(resource)) {
            released = holder.release();
            assertThat(holder.get()).isNull();
        }
        assertThat(closed).isFalse();
        assertThat(released).isSameAs(resource);
    }

    @Test
    void closeWithNullResourceIsNoop() throws Exception {
        try (var holder = new ReleasableResource<AutoCloseable>(null)) {
            assertThat(holder.get()).isNull();
        }
        // No exception thrown
    }

    @Test
    void doubleCloseIsIdempotent() throws Exception {
        var closeCount = new java.util.concurrent.atomic.AtomicInteger(0);
        AutoCloseable resource = closeCount::incrementAndGet;

        var holder = new ReleasableResource<>(resource);
        holder.close();
        holder.close();
        assertThat(closeCount.get()).isEqualTo(1);
    }
}
