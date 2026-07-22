package com.onec.log.parser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Performance benchmark for the {@link BracketsListReader} hot path — the quoted-string quote scan,
 * which is SIMD-accelerated via the Vector API ({@code jdk.incubator.vector}) when available, with a
 * scalar fallback (task 8.3.1 / D4.12).
 *
 * <p>This follows the project's existing perf-test convention (see
 * {@code com.onec.log.manager.PerformanceBenchmarkTest}): a JUnit test tagged {@code perf}, excluded
 * from the normal build via {@code surefire.excludedGroups=perf}. There is no JMH dependency in the
 * project; the harness here is intentionally minimal (warmup + steady-state timing via
 * {@code System.nanoTime()}) and logs results rather than gating on absolute timings.
 *
 * <p>Run it explicitly:
 * <pre>
 * ./mvnw test -Dtest=QuoteScanBenchmarkTest -pl onec-log-parser -am -Dgroups=perf
 * </pre>
 * The surefire {@code argLine} already adds {@code --add-modules jdk.incubator.vector}, so the SIMD
 * path is active. The two benchmarks assert only correctness invariants (scalar and SIMD agree, all
 * nodes parse) to stay non-flaky in CI; the throughput numbers are emitted to the log for tracking.
 *
 * <ol>
 *   <li>{@link #quoteScanScalarVsVector()} — micro: scan an 8 KiB buffer for the closing quote at
 *       several positions, scalar vs SIMD;</li>
 *   <li>{@link #endToEndQuoteHeavyParse()} — macro: parse a synthetic quote-heavy 1C log through the
 *       public {@link BracketsListReader#nextNodeAsString()} API, which drives the SIMD scan.</li>
 * </ol>
 */
@Tag("perf")
class QuoteScanBenchmarkTest {

    private static final Logger log = LoggerFactory.getLogger(QuoteScanBenchmarkTest.class);

    private static final boolean VECTOR_AVAILABLE =
            ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent();

    /** Scan-buffer size used by {@code BracketsListReader.readQuotedStringBulk}. */
    private static final int BUF = 8192;
    private static final int WARMUP_ITERS = 20_000;
    private static final int MEASURE_ITERS = 100_000;

    @Test
    void quoteScanScalarVsVector() {
        assumeTrue(VECTOR_AVAILABLE,
                "jdk.incubator.vector not on the module path; run with --add-modules jdk.incubator.vector");

        log.info("=== Quote-scan micro-benchmark (buffer={} chars) ===", BUF);
        log.info("{}", String.format("%-12s %14s %14s %10s", "quote@pos", "scalar ns/op", "vector ns/op", "speedup"));
        log.info("{}", "-".repeat(54));

        for (int pos : new int[]{128, 1024, 4096, BUF - 1}) {
            char[] buf = bufferWithQuoteAt(pos);
            Object support = BracketsListReader.VectorSupport.create(buf);

            // Correctness gate: scalar must find the quote, and SIMD must agree with scalar.
            int scalarIdx = BracketsListReader.findQuoteScalar(buf, 0, BUF);
            int vectorIdx = BracketsListReader.VectorSupport.findQuote(support, buf, 0, BUF);
            assertEquals(pos, scalarIdx, "scalar must find the quote at the expected position");
            assertEquals(scalarIdx, vectorIdx, "SIMD and scalar must agree on the quote index");

            double scalarNs = timeScalar(buf);
            double vectorNs = timeVector(support, buf);
            double speedup = vectorNs > 0 ? scalarNs / vectorNs : Double.NaN;
            log.info("{}", String.format("%-12d %14.2f %14.2f %9.2fx", pos, scalarNs, vectorNs, speedup));
        }
    }

    @Test
    void endToEndQuoteHeavyParse() throws Exception {
        int nodes = 2_000;
        int payloadLen = 1_500;
        String log1c = quoteHeavyLog(nodes, payloadLen);
        byte[] bytes = log1c.getBytes(StandardCharsets.UTF_8);
        double mb = bytes.length / (1024.0 * 1024);

        log.info("=== End-to-end quote-heavy parse (vector={}) ===", VECTOR_AVAILABLE);
        log.info("Payload: {} nodes, {} MB", nodes, String.format("%.2f", mb));

        // Warmup to let the JIT compile the parse + scan path.
        parseAll(log1c);
        parseAll(log1c);

        long start = System.nanoTime();
        int parsed = parseAll(log1c);
        long elapsed = System.nanoTime() - start;

        double sec = elapsed / 1_000_000_000.0;
        log.info("Parsed {} nodes in {} -> {} nodes/sec, {} MB/sec",
                parsed, formatNs(elapsed),
                String.format("%,.0f", parsed / sec),
                String.format("%,.1f", mb / sec));
        assertTrue(parsed >= nodes, "expected all nodes to be parsed, got " + parsed);
    }

    // === harness ===

    private static double timeScalar(char[] buf) {
        long sink = 0;
        for (int i = 0; i < WARMUP_ITERS; i++) {
            sink += BracketsListReader.findQuoteScalar(buf, 0, BUF);
        }
        long start = System.nanoTime();
        for (int i = 0; i < MEASURE_ITERS; i++) {
            sink += BracketsListReader.findQuoteScalar(buf, 0, BUF);
        }
        long ns = System.nanoTime() - start;
        blackhole(sink);
        return (double) ns / MEASURE_ITERS;
    }

    private static double timeVector(Object support, char[] buf) {
        long sink = 0;
        for (int i = 0; i < WARMUP_ITERS; i++) {
            sink += BracketsListReader.VectorSupport.findQuote(support, buf, 0, BUF);
        }
        long start = System.nanoTime();
        for (int i = 0; i < MEASURE_ITERS; i++) {
            sink += BracketsListReader.VectorSupport.findQuote(support, buf, 0, BUF);
        }
        long ns = System.nanoTime() - start;
        blackhole(sink);
        return (double) ns / MEASURE_ITERS;
    }

    /** Cheap dead-code-elimination guard: consume the accumulator so the JIT cannot drop the loop. */
    private static void blackhole(long sink) {
        if (sink == Long.MIN_VALUE) {
            log.trace("unreachable sink {}", sink);
        }
    }

    private static char[] bufferWithQuoteAt(int pos) {
        char[] buf = new char[BUF];
        Arrays.fill(buf, 'a');
        buf[pos] = '"';
        return buf;
    }

    private static int parseAll(String data) throws Exception {
        int count = 0;
        try (var reader = new BracketsListReader(new StringReader(data), BUF)) {
            while (reader.nextNodeAsString() != null) {
                count++;
            }
        }
        return count;
    }

    /** Builds {@code nodes} 1C-style records, each with a long quoted payload to exercise the SIMD scan. */
    private static String quoteHeavyLog(int nodes, int payloadLen) {
        String payload = "x".repeat(payloadLen);
        StringBuilder sb = new StringBuilder(nodes * (payloadLen + 40));
        for (int i = 0; i < nodes; i++) {
            sb.append('{').append(i).append(",1,\"").append(payload).append("\",N}\n");
        }
        return sb.toString();
    }

    private static String formatNs(long nanos) {
        double ms = nanos / 1_000_000.0;
        return ms >= 1000 ? String.format("%.2fs", ms / 1000) : String.format("%.1fms", ms);
    }
}
