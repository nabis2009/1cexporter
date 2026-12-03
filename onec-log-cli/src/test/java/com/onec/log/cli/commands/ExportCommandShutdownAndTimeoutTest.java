package com.onec.log.cli.commands;

import com.onec.log.cli.PicocliTestFactory;
import com.onec.log.core.CancellationToken;
import com.onec.log.core.EventLogWriter;
import com.onec.log.model.EventLogItem;
import com.onec.log.parser.reader.LgfReader;
import com.onec.log.parser.reader.LgpReader;
import com.onec.log.testkit.TestDataGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for CLI graceful shutdown on SIGINT/Ctrl+C and active cancellation of hung writes
 * on {@code --write-timeout} (GitLab #67).
 *
 * <p>Every scenario below fails on the pre-#67 implementation:
 * <ul>
 *   <li>{@code .orTimeout().join()} completed the future with {@code TimeoutException} without calling
 *       {@code cancel(true)}, and never bounded blocking {@code writeEventLogDataAsync} implementations.</li>
 *   <li>No shutdown hook was registered and {@code CancellationToken.NONE} was passed to the reader,
 *       so Ctrl+C terminated the JVM without flushing buffered batches or closing the writer.</li>
 * </ul>
 */
@DisplayName("ExportCommand - Graceful Shutdown & Write Timeout Cancellation (#67)")
class ExportCommandShutdownAndTimeoutTest {

    @TempDir
    Path tempDir;

    private Path lgpPath;

    @BeforeEach
    void setUp() throws IOException {
        lgpPath = tempDir.resolve("test.lgp");
        Files.createFile(lgpPath);
        Files.createFile(tempDir.resolve("1Cv8.lgf"));
    }

    @Test
    @DisplayName("write timeout actively calls cancel(true) on the hung write CompletableFuture")
    void writeTimeoutActivelyCancelsHungAsyncFuture() throws Exception {
        AtomicBoolean cancelCalledWithInterrupt = new AtomicBoolean(false);
        CompletableFuture<Void> hungFuture = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                cancelCalledWithInterrupt.set(mayInterruptIfRunning);
                return super.cancel(mayInterruptIfRunning);
            }
        };

        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        EventLogWriter writerMock = mock(EventLogWriter.class);
        when(lgpMock.readNextEventLogItem(any(CancellationToken.class)))
                .thenReturn(TestDataGenerator.createMinimal())
                .thenReturn(null);
        when(writerMock.writeEventLogDataAsync(any())).thenReturn(hungFuture);

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(writerMock).when(cmdBean).createWriter();
        doReturn(Duration.ofMillis(120)).when(cmdBean).resolveWriteTimeout();
        doReturn(Duration.ofMillis(300)).when(cmdBean).resolveShutdownTimeout();

        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        int exitCode = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123"));

        assertThat(exitCode).isEqualTo(1);
        assertThat(hungFuture.isCancelled()).as("hung write future must be cancelled").isTrue();
        assertThat(cancelCalledWithInterrupt.get()).as("cancel must pass mayInterruptIfRunning=true").isTrue();
        assertThat(err.toString()).contains("timed out").contains("cancelled");
        verify(writerMock).close();
    }

    @Test
    @DisplayName("write timeout interrupts a blocking writeEventLogDataAsync implementation (HTTP/ES/OS/Logstash shape)")
    void writeTimeoutInterruptsBlockingWriteImplementation() throws Exception {
        CountDownLatch enteredWrite = new CountDownLatch(1);
        CountDownLatch interruptedInWrite = new CountDownLatch(1);

        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        EventLogWriter writerMock = mock(EventLogWriter.class);
        when(lgpMock.readNextEventLogItem(any(CancellationToken.class)))
                .thenReturn(TestDataGenerator.createMinimal())
                .thenReturn(null);
        when(writerMock.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            enteredWrite.countDown();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException _) {
                interruptedInWrite.countDown();
                Thread.currentThread().interrupt();
            }
            return CompletableFuture.completedFuture(null);
        });

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(writerMock).when(cmdBean).createWriter();
        doReturn(Duration.ofMillis(120)).when(cmdBean).resolveWriteTimeout();
        doReturn(Duration.ofMillis(300)).when(cmdBean).resolveShutdownTimeout();

        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        int exitCode = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                cmd.execute(lgpPath.toString(), "-t", "loki", "--loki-url", "http://localhost:3100"));

        assertThat(exitCode).isEqualTo(1);
        assertThat(enteredWrite.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(interruptedInWrite.await(2, TimeUnit.SECONDS))
                .as("blocking writer thread must be interrupted when --write-timeout expires")
                .isTrue();
        assertThat(err.toString()).contains("timed out");
        verify(writerMock).close();
    }

    @Test
    @DisplayName("Ctrl+C during storage export flushes buffered batch, closes writer and readers, and unblocks shutdown hook")
    void ctrlCFlushesBufferedBatchAndClosesWriterBeforeHookReturns() throws Exception {
        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        EventLogWriter writerMock = mock(EventLogWriter.class);

        AtomicReference<Thread> capturedHook = new AtomicReference<>();
        CountDownLatch twoEventsRead = new CountDownLatch(1);
        AtomicInteger readCount = new AtomicInteger();
        List<Integer> writtenBatchSizes = Collections.synchronizedList(new ArrayList<>());

        when(lgpMock.readNextEventLogItem(any(CancellationToken.class))).thenAnswer(inv -> {
            CancellationToken token = inv.getArgument(0);
            int n = readCount.incrementAndGet();
            if (n <= 2) {
                return TestDataGenerator.createMinimal();
            }
            // Wait until shutdown hook fires on the 3rd event (simulating Ctrl+C mid-export
            // while 2 events sit buffered below --batch-size 100).
            twoEventsRead.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!token.isCancellationRequested() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            return token.isCancellationRequested() ? null : TestDataGenerator.createMinimal();
        });

        when(writerMock.writeEventLogDataAsync(any())).thenAnswer(inv -> {
            List<?> batch = inv.getArgument(0);
            writtenBatchSizes.add(batch.size());
            return CompletableFuture.completedFuture(null);
        });

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(writerMock).when(cmdBean).createWriter();
        doReturn(Duration.ofSeconds(2)).when(cmdBean).resolveShutdownTimeout();
        doAnswer(inv -> {
            CliShutdownCoordinator coord = inv.getArgument(0);
            Thread hook = coord.newHookThread();
            capturedHook.set(hook);
            return hook;
        }).when(cmdBean).registerShutdownHook(any());

        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        CompletableFuture<Integer> exportFuture = CompletableFuture.supplyAsync(() ->
                cmd.execute(lgpPath.toString(), "-t", "clickhouse",
                        "--ch-url", "jdbc:clickhouse://localhost:8123", "--batch-size", "100"));

        assertThat(twoEventsRead.await(3, TimeUnit.SECONDS)).isTrue();
        Thread hook = capturedHook.get();
        assertThat(hook).as("shutdown hook must be registered").isNotNull();

        // Simulate JVM running the shutdown hook on Ctrl+C (SIGINT).
        hook.start();
        hook.join(3_000);
        assertThat(hook.isAlive()).as("shutdown hook must return once flush and close complete").isFalse();

        int exitCode = exportFuture.get(3, TimeUnit.SECONDS);
        assertThat(exitCode).isEqualTo(ExportCommand.EXIT_CODE_INTERRUPTED);
        assertThat(writtenBatchSizes).as("2 buffered events must be flushed before exit").containsExactly(2);
        verify(writerMock).close();
        verify(lgpMock).close();
        verify(lgfMock).close();
        assertThat(err.toString()).contains("flushed 2 buffered event(s)");
    }

    @Test
    @DisplayName("Ctrl+C during hung write respects shutdown budget, cancels write, reports explicit message, and unblocks hook")
    void ctrlCDuringHungWriteCancelsAndReportsExplicitMessageWhenBudgetExpires() throws Exception {
        CountDownLatch enteredWrite = new CountDownLatch(1);
        CompletableFuture<Void> hungFuture = new CompletableFuture<>();
        AtomicReference<Thread> capturedHook = new AtomicReference<>();

        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        EventLogWriter writerMock = mock(EventLogWriter.class);
        when(lgpMock.readNextEventLogItem(any(CancellationToken.class)))
                .thenReturn(TestDataGenerator.createMinimal())
                .thenReturn(null);
        when(writerMock.writeEventLogDataAsync(any())).thenAnswer(_ -> {
            enteredWrite.countDown();
            return hungFuture;
        });

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(writerMock).when(cmdBean).createWriter();
        doReturn(Duration.ofSeconds(30)).when(cmdBean).resolveWriteTimeout();
        doReturn(Duration.ofMillis(150)).when(cmdBean).resolveShutdownTimeout();
        doAnswer(inv -> {
            CliShutdownCoordinator coord = inv.getArgument(0);
            Thread hook = coord.newHookThread();
            capturedHook.set(hook);
            return hook;
        }).when(cmdBean).registerShutdownHook(any());

        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        CompletableFuture<Integer> exportFuture = CompletableFuture.supplyAsync(() ->
                cmd.execute(lgpPath.toString(), "-t", "clickhouse",
                        "--ch-url", "jdbc:clickhouse://localhost:8123", "--batch-size", "1"));

        assertThat(enteredWrite.await(3, TimeUnit.SECONDS)).isTrue();
        Thread hook = capturedHook.get();
        assertThat(hook).isNotNull();

        hook.start();
        hook.join(3_000);
        assertThat(hook.isAlive()).as("shutdown hook must not hang on a stuck backend write").isFalse();

        int exitCode = exportFuture.get(3, TimeUnit.SECONDS);
        assertThat(exitCode).isEqualTo(ExportCommand.EXIT_CODE_INTERRUPTED);
        assertThat(hungFuture.isCancelled()).as("hung in-flight write must be cancelled when shutdown budget expires").isTrue();
        verify(writerMock).close();
        assertThat(err.toString())
                .contains("did not complete within shutdown timeout")
                .contains("cancelled")
                .contains("delivery status");
    }

    @Test
    @DisplayName("Ctrl+C during stdout export flushes stdout cleanly and writes notice only to stderr")
    void ctrlCDuringStdoutFlushesCleanJsonAndReportsOnStderr() throws Exception {
        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        AtomicReference<Thread> capturedHook = new AtomicReference<>();
        CountDownLatch firstEventRead = new CountDownLatch(1);
        AtomicInteger readCount = new AtomicInteger();

        when(lgpMock.readNextEventLogItem(any(CancellationToken.class))).thenAnswer(inv -> {
            CancellationToken token = inv.getArgument(0);
            if (readCount.incrementAndGet() == 1) {
                return TestDataGenerator.createMinimal();
            }
            firstEventRead.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!token.isCancellationRequested() && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            return null;
        });

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doAnswer(inv -> {
            CliShutdownCoordinator coord = inv.getArgument(0);
            Thread hook = coord.newHookThread();
            capturedHook.set(hook);
            return hook;
        }).when(cmdBean).registerShutdownHook(any());

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setOut(new PrintWriter(out));
        cmd.setErr(new PrintWriter(err));

        CompletableFuture<Integer> exportFuture = CompletableFuture.supplyAsync(() ->
                cmd.execute(lgpPath.toString(), "-f", "json"));

        assertThat(firstEventRead.await(3, TimeUnit.SECONDS)).isTrue();
        Thread hook = capturedHook.get();
        hook.start();
        hook.join(3_000);

        int exitCode = exportFuture.get(3, TimeUnit.SECONDS);
        assertThat(exitCode).isEqualTo(ExportCommand.EXIT_CODE_INTERRUPTED);
        assertThat(out.toString().trim()).startsWith("{").endsWith("}");
        assertThat(out.toString()).doesNotContain("interrupted");
        assertThat(err.toString()).contains("Export interrupted");
        verify(lgpMock).close();
        verify(lgfMock).close();
    }

    @Test
    @DisplayName("shutdown hook is unregistered cleanly after a normal export finishes")
    void shutdownHookIsUnregisteredOnNormalCompletion() throws Exception {
        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        when(lgpMock.readNextEventLogItem(any(CancellationToken.class))).thenReturn(null);

        AtomicReference<Thread> registered = new AtomicReference<>();
        AtomicReference<Thread> unregistered = new AtomicReference<>();

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doAnswer(inv -> {
            Thread hook = ((CliShutdownCoordinator) inv.getArgument(0)).newHookThread();
            registered.set(hook);
            return hook;
        }).when(cmdBean).registerShutdownHook(any());
        doAnswer(inv -> {
            unregistered.set(inv.getArgument(0));
            return null;
        }).when(cmdBean).unregisterShutdownHook(any());

        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        int exitCode = cmd.execute(lgpPath.toString(), "-f", "json");

        assertThat(exitCode).isZero();
        assertThat(registered.get()).isNotNull();
        assertThat(unregistered.get()).isSameAs(registered.get());
    }

    @Test
    @DisplayName("bounded close reports explicit warning when writer.close() hangs during shutdown")
    void hangingWriterCloseIsBoundedAndReportedExplicitly() throws Exception {
        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch releaseClose = new CountDownLatch(1);

        LgfReader lgfMock = mock(LgfReader.class);
        LgpReader lgpMock = mock(LgpReader.class);
        EventLogWriter writerMock = mock(EventLogWriter.class);
        when(lgpMock.readNextEventLogItem(any(CancellationToken.class)))
                .thenReturn(TestDataGenerator.createMinimal())
                .thenReturn(null);
        when(writerMock.writeEventLogDataAsync(any())).thenReturn(new CompletableFuture<>());
        doAnswer(_ -> {
            closeEntered.countDown();
            releaseClose.await(5, TimeUnit.SECONDS);
            return null;
        }).when(writerMock).close();

        ExportCommand cmdBean = spy(new ExportCommand());
        doReturn(lgfMock).when(cmdBean).createLgfReader(anyString());
        doReturn(lgpMock).when(cmdBean).createLgpReader(anyString(), any(LgfReader.class));
        doReturn(writerMock).when(cmdBean).createWriter();
        doReturn(Duration.ofMillis(80)).when(cmdBean).resolveWriteTimeout();
        doReturn(Duration.ofMillis(100)).when(cmdBean).resolveShutdownTimeout();

        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(cmdBean, new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        try {
            int exitCode = assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                    cmd.execute(lgpPath.toString(), "-t", "clickhouse", "--ch-url", "jdbc:clickhouse://localhost:8123"));

            assertThat(exitCode).isEqualTo(1);
            assertThat(closeEntered.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(err.toString())
                    .contains("timed out")
                    .contains("did not finish closing");
        } finally {
            releaseClose.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "-10"})
    @DisplayName("non-positive --shutdown-timeout is rejected with exit code 1")
    void rejectsInvalidShutdownTimeout(String timeout) {
        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(new ExportCommand(), new PicocliTestFactory());
        cmd.setErr(new PrintWriter(err));

        int exitCode = cmd.execute(lgpPath.toString(), "--shutdown-timeout", timeout);

        assertThat(exitCode).isEqualTo(1);
        assertThat(err.toString()).contains("--shutdown-timeout");
    }
}
