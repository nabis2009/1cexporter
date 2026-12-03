package com.onec.log.manager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Регрессия на обрыв graceful shutdown в standalone-режиме.
 *
 * <p>Поведение, ради которого заведён тест, воспроизводится только в настоящей JVM: раньше хук
 * возвращался сразу после {@code countDown()}, и процесс завершался, не дожидаясь главного потока
 * внутри {@code ExportersManager.stop()}. Внутрипроцессный тест этого не поймает — гасит процесс
 * сама JVM после отработки последнего хука.
 *
 * <p>{@link Process#destroy()} на Unix шлёт SIGTERM, поэтому тест ограничен Linux и macOS: на
 * Windows тот же вызов завершает процесс принудительно, и проверять было бы нечего.
 *
 * <p>Вывод дочернего процесса идёт в файл, а не в pipe: после завершения процесса JDK закрывает
 * потоки, и дочитывание остатка из {@code Process.getInputStream()} упирается в
 * {@code IOException: Stream closed}.
 *
 * <p>Дочерняя JVM наследует {@code java.class.path} surefire-форка. При текущих настройках
 * ({@code useSystemClassLoader=true}) это manifest-only booter jar, и тест-классы доступны через
 * его {@code Class-Path}. Зависимость неявная: переключение surefire на
 * {@code useSystemClassLoader=false} или {@code useManifestOnlyJar=false} её ломает — тогда путь
 * к классам придётся собирать иначе.
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
class ShutdownHookJvmTest {

    private static final long PROBE_START_TIMEOUT_MS = 30_000;
    private static final long POLL_INTERVAL_MS = 50;
    private static final long PROBE_EXIT_TIMEOUT_SEC = 30;

    @TempDir
    Path tempDir;

    @Test
    @Timeout(90)
    void jvmWaitsForStopToCompleteOnSigterm() throws Exception {
        Path outputFile = tempDir.resolve("probe-output.txt");
        Process probe = startProbe(outputFile);

        try {
            awaitMarker(outputFile, ShutdownHookProbe.STARTED);

            probe.destroy(); // SIGTERM

            assertTrue(probe.waitFor(PROBE_EXIT_TIMEOUT_SEC, TimeUnit.SECONDS),
                    "probe did not exit after SIGTERM");
        } finally {
            probe.destroyForcibly();
        }

        String output = readOutput(outputFile);
        assertTrue(output.contains(ShutdownHookProbe.STOP_COMPLETED),
                "JVM exited before the stop sequence completed; output: " + output);
    }

    private Process startProbe(Path outputFile) throws IOException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ShutdownHookProbe.class.getName())
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile())
                .start();
    }

    private static void awaitMarker(Path outputFile, String marker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_START_TIMEOUT_MS);
        String output = "";
        while (System.nanoTime() < deadline) {
            output = readOutput(outputFile);
            if (output.contains(marker)) {
                return;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        // Без вывода дочерней JVM отказ выглядит как «просто не запустилось»: настоящая причина
        // (например, несобравшийся classpath) лежит именно здесь.
        fail("probe never reported '" + marker + "'; probe output: <" + output + ">");
    }

    private static String readOutput(Path outputFile) throws IOException {
        return Files.exists(outputFile) ? Files.readString(outputFile, StandardCharsets.UTF_8) : "";
    }
}
