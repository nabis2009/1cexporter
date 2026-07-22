package com.onec.log.exporter.retry;

import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

@FunctionalInterface
public interface RetryStrategy {

    <T> T execute(Callable<T> action, BooleanSupplier shouldCancel) throws InterruptedException;

    default void execute(Runnable action, BooleanSupplier shouldCancel) throws InterruptedException {
        execute(() -> {
            action.run();
            return null;
        }, shouldCancel);
    }
}
