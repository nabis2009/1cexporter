package com.onec.log.model;

import org.junit.jupiter.api.RepeatedTest;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for thread-safety of BracketsNode.
 *
 * <p>BracketsNode follows a single-writer/multi-reader pattern:
 * the parser builds the AST in a single thread, then the converter
 * reads it concurrently from virtual threads. ArrayList is safe
 * for concurrent reads when no modifications occur.
 */
class BracketsNodeConcurrencyTest {

    private static final int THREAD_COUNT = 10;
    private static final int OPERATIONS_PER_THREAD = 100;

    @RepeatedTest(5)
    void testConcurrentReadAfterBuild() throws InterruptedException {
        BracketsNode root = new BracketsNode();
        int totalNodes = THREAD_COUNT * OPERATIONS_PER_THREAD;

        for (int i = 0; i < totalNodes; i++) {
            root.addNode(new BracketsNode("node-" + i));
        }

        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(THREAD_COUNT);
        AtomicInteger readErrors = new AtomicInteger(0);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < THREAD_COUNT; i++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        for (int j = 0; j < OPERATIONS_PER_THREAD; j++) {
                            assertEquals(totalNodes, root.getCount());
                            for (BracketsNode node : root) {
                                assertNotNull(node);
                                assertNotNull(node.getText());
                            }
                        }
                    } catch (Exception _) {
                        readErrors.incrementAndGet();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Timeout waiting for threads");
        }

        assertEquals(0, readErrors.get(), "Concurrent reads should not throw exceptions");
    }

    @RepeatedTest(5)
    void testConcurrentReadViaGetAndIterator() throws InterruptedException {
        BracketsNode root = new BracketsNode();

        for (int i = 0; i < 100; i++) {
            BracketsNode child = new BracketsNode();
            child.addNode(new BracketsNode("value-" + i));
            root.addNode(child);
        }

        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(THREAD_COUNT);
        AtomicInteger errors = new AtomicInteger(0);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < THREAD_COUNT; i++) {
                final int threadId = i;
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        for (int j = 0; j < OPERATIONS_PER_THREAD; j++) {
                            int idx = (threadId * OPERATIONS_PER_THREAD + j) % 100;
                            BracketsNode child = root.get(idx);
                            assertNotNull(child);
                            assertEquals(1, child.getCount());

                            String text = child.get(0).asString();
                            assertTrue(text.startsWith("value-"));
                        }
                    } catch (Exception _) {
                        errors.incrementAndGet();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            startLatch.countDown();
            assertTrue(doneLatch.await(30, TimeUnit.SECONDS), "Timeout waiting for threads");
        }

        assertEquals(0, errors.get(), "Concurrent reads via get() should not throw exceptions");
    }
}
