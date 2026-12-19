package net.okitsu.ysmepicfightcompat.mesh;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrioritizedConversionOrderTest {
    @Test
    void workerPoolRunsTextureTasksThenLocalPlayerConversionsBeforeBackgroundWork() throws Exception {
        ExecutorService pool = ConversionPriorityScheduler.newWorkerPool(1);
        try {
            CountDownLatch blockerStarted = new CountDownLatch(1);
            CountDownLatch releaseBlocker = new CountDownLatch(1);
            CountDownLatch allFinished = new CountDownLatch(6);
            List<String> order = Collections.synchronizedList(new ArrayList<>());

            pool.execute(() -> {
                blockerStarted.countDown();
                await(releaseBlocker);
            });
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));

            // Queue background conversions first, then local player conversions, then plain texture Runnables.
            pool.execute(ConversionPriorityScheduler.conversionTask(false, () -> {
                order.add("bg-1");
                allFinished.countDown();
            }));
            pool.execute(ConversionPriorityScheduler.conversionTask(false, () -> {
                order.add("bg-2");
                allFinished.countDown();
            }));
            pool.execute(ConversionPriorityScheduler.conversionTask(true, () -> {
                order.add("local-1");
                allFinished.countDown();
            }));
            pool.execute(() -> {
                order.add("tex-1");
                allFinished.countDown();
            });
            pool.execute(ConversionPriorityScheduler.conversionTask(true, () -> {
                order.add("local-2");
                allFinished.countDown();
            }));
            Future<String> submitted = pool.submit(() -> {
                order.add("tex-submit");
                allFinished.countDown();
                return "ok";
            });

            releaseBlocker.countDown();
            assertTrue(allFinished.await(5, TimeUnit.SECONDS));
            assertEquals("ok", submitted.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("tex-1", "tex-submit", "local-1", "local-2", "bg-1", "bg-2"), order);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void permitGateWakesWaitingLocalPlayerConversionsAheadOfBackgroundWaitersAndPreservesPermitsOnInterrupt()
            throws Exception {
        ConversionPriorityScheduler.PermitGate gate = new ConversionPriorityScheduler.PermitGate(1);
        gate.acquire(false);
        assertEquals(0, gate.availablePermits());

        List<String> grantedOrder = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch bgQueued = new CountDownLatch(1);
        CountDownLatch localQueued = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(2);

        Thread background = new Thread(() -> {
            try {
                bgQueued.countDown();
                gate.acquire(false);
                try {
                    grantedOrder.add("bg");
                } finally {
                    gate.release();
                    completed.countDown();
                }
            } catch (InterruptedException unexpected) {
                Thread.currentThread().interrupt();
            }
        });
        background.start();
        assertTrue(bgQueued.await(5, TimeUnit.SECONDS));
        waitUntilWaiting(background);

        Thread cancelled = new Thread(() -> {
            try {
                gate.acquire(true);
                gate.release();
            } catch (InterruptedException expected) {
                Thread.currentThread().interrupt();
            }
        });
        cancelled.start();
        waitUntilWaiting(cancelled);
        cancelled.interrupt();
        cancelled.join(5_000);

        Thread local = new Thread(() -> {
            try {
                localQueued.countDown();
                gate.acquire(true);
                try {
                    grantedOrder.add("local");
                } finally {
                    gate.release();
                    completed.countDown();
                }
            } catch (InterruptedException unexpected) {
                Thread.currentThread().interrupt();
            }
        });
        local.start();
        assertTrue(localQueued.await(5, TimeUnit.SECONDS));
        waitUntilWaiting(local);

        gate.release();
        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("local", "bg"), grantedOrder);
        assertEquals(1, gate.availablePermits());

        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> gate.acquire(true));
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, gate.availablePermits());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void waitUntilWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("Thread did not enter waiting state: " + thread.getState());
    }
}
