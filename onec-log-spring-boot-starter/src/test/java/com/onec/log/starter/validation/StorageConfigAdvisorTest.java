package com.onec.log.starter.validation;

import com.onec.log.starter.OnecLogProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link StorageConfigAdvisor} cross-field advisories (tasks 5.2 / 8.5.2). Pure (no Spring),
 * flat class so surefire reports it correctly on JDK 25.
 */
class StorageConfigAdvisorTest {

    @Test
    void nullPropertiesYieldNoAdvisories() {
        assertThat(StorageConfigAdvisor.advisories(null)).isEmpty();
    }

    @Test
    void allDisabledYieldsNoAdvisories() {
        assertThat(StorageConfigAdvisor.advisories(new OnecLogProperties())).isEmpty();
    }

    @Test
    void elasticsearchWithoutDeterministicIdsIsAdvised() {
        OnecLogProperties p = new OnecLogProperties();
        p.getElasticsearch().setEnabled(true);
        p.getElasticsearch().setDeterministicIds(false);

        List<String> advisories = StorageConfigAdvisor.advisories(p);
        assertThat(advisories).hasSize(1);
        assertThat(advisories.get(0)).contains("Elasticsearch").contains("deterministic-ids");
    }

    @Test
    void elasticsearchWithDeterministicIdsIsNotAdvised() {
        OnecLogProperties p = new OnecLogProperties();
        p.getElasticsearch().setEnabled(true);
        p.getElasticsearch().setDeterministicIds(true);

        assertThat(StorageConfigAdvisor.advisories(p)).isEmpty();
    }

    @Test
    void disabledElasticsearchIsNotAdvised() {
        OnecLogProperties p = new OnecLogProperties();
        p.getElasticsearch().setEnabled(false);
        p.getElasticsearch().setDeterministicIds(false);

        assertThat(StorageConfigAdvisor.advisories(p)).isEmpty();
    }

    @Test
    void opensearchWithoutDeterministicIdsIsAdvised() {
        OnecLogProperties p = new OnecLogProperties();
        p.getOpensearch().setEnabled(true);
        p.getOpensearch().setDeterministicIds(false);

        List<String> advisories = StorageConfigAdvisor.advisories(p);
        assertThat(advisories).hasSize(1);
        assertThat(advisories.get(0)).contains("OpenSearch").contains("deterministic-ids");
    }

    @Test
    void spillWithFileBackendIsAdvised() {
        OnecLogProperties p = new OnecLogProperties();
        p.getSpill().setEnabled(true);
        p.getFile().setEnabled(true);

        List<String> advisories = StorageConfigAdvisor.advisories(p);
        assertThat(advisories).anySatisfy(a -> assertThat(a).contains("Spill").contains("File"));
    }

    @Test
    void spillWithoutFileBackendIsNotAdvisedForSpill() {
        OnecLogProperties p = new OnecLogProperties();
        p.getSpill().setEnabled(true);
        p.getFile().setEnabled(false);

        assertThat(StorageConfigAdvisor.advisories(p))
                .noneSatisfy(a -> assertThat(a).contains("Spill"));
    }
}
