package com.onec.log.manager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;

public class Program {

    private static final Logger logger = LoggerFactory.getLogger(Program.class);

    public static void main(String[] args) {
        try {
            run();
        } catch (Exception e) {
            logger.error("Application failed", e);
            System.exit(1);
        }
    }

    private static void run() {
        Configuration configuration = ConfigurationLoader.load();
        logger.info("Loaded configuration: {}", configuration);

        CountDownLatch stopLatch = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stopLatch.countDown();
            logger.info("Shutdown signal received...");
        }));

        try (ExportersManager manager = new ExportersManager(configuration)) {
            manager.start();
            stopLatch.await();
            logger.info("Application stopped.");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            logger.info("Application interrupted.");
        }
    }
}
