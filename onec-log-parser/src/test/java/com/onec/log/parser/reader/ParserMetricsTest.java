package com.onec.log.parser.reader;

import com.onec.log.core.CancellationToken;
import com.onec.log.model.ObjectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ParserMetricsTest {

    @Test
    void noopShouldNotThrowOnRecordEventParsed() {
        assertThatCode(() -> ParserMetrics.NOOP.recordEventParsed("test.lgp", 100))
                .doesNotThrowAnyException();
    }

    @Test
    void noopShouldNotThrowOnRecordEventSkipped() {
        assertThatCode(() -> ParserMetrics.NOOP.recordEventSkipped("test.lgp"))
                .doesNotThrowAnyException();
    }

    @Test
    void noopShouldNotThrowOnRegisterCacheGauges() {
        assertThatCode(() -> ParserMetrics.NOOP.registerCacheGauges(
                "/path/1Cv8.lgf",
                () -> 0.5,
                () -> 100,
                () -> 10
        )).doesNotThrowAnyException();
    }

    @Test
    void noopInstanceShouldBeAvailable() {
        assertThat(ParserMetrics.NOOP).isNotNull();
    }

    @SuppressWarnings({"unchecked", "null"})
    @Test
    void lgfReaderShouldRegisterCacheGaugesWithCorrectArguments(@TempDir Path tempDir) throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{2,\"Computer1\",1}\n{3,\"Application1\",1}\n");

        ParserMetrics metrics = mock(ParserMetrics.class);

        try (LgfReader reader = new LgfReader(lgfFile.toString(), 100, Duration.ofMinutes(5), metrics)) {
            var lgfPathCaptor = ArgumentCaptor.forClass(String.class);
            var hitRateCaptor = ArgumentCaptor.forClass(Supplier.class);
            var sizeCaptor = ArgumentCaptor.forClass(Supplier.class);
            var evictionCaptor = ArgumentCaptor.forClass(Supplier.class);

            verify(metrics).registerCacheGauges(
                    lgfPathCaptor.capture(),
                    hitRateCaptor.capture(),
                    sizeCaptor.capture(),
                    evictionCaptor.capture()
            );

            assertThat(lgfPathCaptor.getValue()).isEqualTo(lgfFile.toString());
            assertThat(hitRateCaptor.getValue()).isNotNull();
            assertThat(sizeCaptor.getValue()).isNotNull();
            assertThat(evictionCaptor.getValue()).isNotNull();

            assertThat(sizeCaptor.getValue().get()).isEqualTo(0L);

            reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            assertThat(((Number) sizeCaptor.getValue().get()).longValue()).isGreaterThan(0);
        }
    }

    @SuppressWarnings({"unchecked", "null"})
    @Test
    void lgfReaderShouldReportHitRateAfterCacheHit(@TempDir Path tempDir) throws IOException {
        Path lgfFile = tempDir.resolve("1Cv8.lgf");
        Files.writeString(lgfFile, "{2,\"TestPC\",1}\n");

        ParserMetrics metrics = mock(ParserMetrics.class);

        try (LgfReader reader = new LgfReader(lgfFile.toString(), 100, Duration.ofMinutes(5), metrics)) {
            var hitRateCaptor = ArgumentCaptor.forClass(Supplier.class);
            verify(metrics).registerCacheGauges(any(), hitRateCaptor.capture(), any(), any());

            reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);
            reader.getObjectValue(ObjectType.COMPUTERS, 1, CancellationToken.NONE);

            Number hitRate = (Number) hitRateCaptor.getValue().get();
            assertThat(hitRate.doubleValue()).isGreaterThan(0.0);
        }
    }
}
