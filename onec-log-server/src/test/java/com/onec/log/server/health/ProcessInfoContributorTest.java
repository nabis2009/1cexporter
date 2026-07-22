package com.onec.log.server.health;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

@DisplayName("ProcessInfoContributor")
class ProcessInfoContributorTest {

    private final ProcessInfoContributor contributor = new ProcessInfoContributor();

    @Test
    @DisplayName("should contribute process details without throwing")
    void shouldContributeProcessDetails() {
        var builder = new Info.Builder();

        assertThatNoException().isThrownBy(() -> contributor.contribute(builder));

        Info info = builder.build();
        assertThat(info.getDetails()).containsKey("process");
    }

    @Test
    @DisplayName("should include uptime and memory in process details")
    @SuppressWarnings("unchecked")
    void shouldIncludeUptimeAndMemory() {
        var builder = new Info.Builder();

        contributor.contribute(builder);

        Info info = builder.build();
        var process = (java.util.Map<String, Object>) info.getDetails().get("process");
        assertThat(process).containsKeys("uptime", "memory");
        assertThat((long) process.get("uptime")).isNotNegative();
    }
}
