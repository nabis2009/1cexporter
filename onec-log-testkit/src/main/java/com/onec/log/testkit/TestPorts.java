package com.onec.log.testkit;

import java.io.IOException;
import java.net.ServerSocket;

/**
 * Порты localhost для тестов недоступного узла.
 */
public final class TestPorts {

    private TestPorts() {
        throw new UnsupportedOperationException("Utility class");
    }

    /**
     * Порт, который никто не слушает: свободный порт занимается на миг и сразу отпускается. Подключение
     * к нему получает отказ сразу, без таймаута.
     *
     * @return номер порта
     * @throws IOException если свободный порт не удалось занять
     */
    public static int closedPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0)) {
            return probe.getLocalPort();
        }
    }
}
