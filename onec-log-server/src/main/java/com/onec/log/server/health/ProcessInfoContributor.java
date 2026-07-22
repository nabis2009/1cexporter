package com.onec.log.server.health;

import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.util.Map;
import java.util.Objects;

@Component
public class ProcessInfoContributor implements InfoContributor {

    @Override
    public void contribute(Info.Builder builder) {
        var runtime = ManagementFactory.getRuntimeMXBean();
        var memory = ManagementFactory.getMemoryMXBean();

        builder.withDetail("app", Map.of(
                "springBootVersion", Objects.toString(SpringBootVersion.getVersion(), "unknown")
        ));

        builder.withDetail("process", Map.of(
                "uptime", runtime.getUptime() / 1000,
                "memory", Map.of(
                        "heap", memory.getHeapMemoryUsage().getUsed()
                )
        ));
    }
}
