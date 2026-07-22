package com.onec.log.starter;

import com.onec.log.starter.validation.StorageConfigAdvisor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
@AutoConfiguration(afterName = "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration")
@EnableConfigurationProperties(OnecLogProperties.class)
@ConditionalOnClass(OnecLogProperties.class)
@ConditionalOnProperty(prefix = "onec.log", name = "enabled", havingValue = "true", matchIfMissing = true)
@Import(ExportersManagerAutoConfiguration.class)
public class OnecLogAutoConfiguration {

    public OnecLogAutoConfiguration(OnecLogProperties properties) {
        // Emit non-fatal cross-field configuration advisories at startup (tasks 5.2 / 8.5.2).
        StorageConfigAdvisor.logAdvisories(properties);
    }
}
