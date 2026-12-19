package net.okitsu.ysmepicfightcompat.mesh;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RunnableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Prioritizes lightweight texture preparation/decode tasks and local-player model conversions
 * ahead of background remote conversions while preserving FIFO order within each priority tier.
 */
final class ConversionPriorityScheduler {
    static final int PRIORITY_TEXTURE_WORK = 0;
    static final int PRIORITY_LOCAL_PLAYER_CONVERSION = 1;
    static final int PRIORITY_BACKGROUND_CONVERSION = 2;

    private static final AtomicLong SEQUENCE = new AtomicLong();

    private ConversionPriorityScheduler() {
    }

    static Runnable conversionTask(boolean highPriority, Runnable action) {
        Objects.requireNonNull(action, "action");
        int priority = highPriority
                ? PRIORITY_LOCAL_PLAYER_CONVERSION
                : PRIORITY_BACKGROUND_CONVERSION;
        return new PrioritizedTask(priority, SEQUENCE.getAndIncrement(), action);
    }

    static ExecutorService newWorkerPool(int threads) {
        int poolSize = Math.max(1, threads);
        return new ThreadPoolExecutor(
                poolSize,
                poolSize,
                0L,
                TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                task -> {
                    Thread worker = new Thread(task, "ysm-ef-model-converter");
                    worker.setDaemon(true);
                    return worker;
                }) {
            @Override
            public void execute(Runnable command) {
                Objects.requireNonNull(command, "command");
                if (command instanceof PrioritizedTask || command instanceof PrioritizedFutureTask<?>) {
                    super.execute(command);
                    return;
                }
                super.execute(new PrioritizedTask(
                        PRIORITY_TEXTURE_WORK, SEQUENCE.getAndIncrement(), command));
            }

            @Override
            protected <T> RunnableFuture<T> newTaskFor(Runnable runnable, T value) {
                int priority = runnable instanceof PrioritizedTask task
                        ? task.priority
                        : PRIORITY_TEXTURE_WORK;
                return new PrioritizedFutureTask<>(
                        priority, SEQUENCE.getAndIncrement(), runnable, value);
            }

            @Override
            protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return new PrioritizedFutureTask<>(
                        PRIORITY_TEXTURE_WORK, SEQUENCE.getAndIncrement(), callable);
            }
        };
    }

    private interface OrderedEntry extends Comparable<OrderedEntry> {
        int priority();

        long sequence();

        @Override
        default int compareTo(OrderedEntry other) {
            int byPriority = Integer.compare(priority(), other.priority());
            return byPriority != 0 ? byPriority : Long.compare(sequence(), other.sequence());
        }
    }

    static final class PrioritizedTask implements Runnable, OrderedEntry {
        private final int priority;
        private final long sequence;
        private final Runnable delegate;

        PrioritizedTask(int priority, long sequence, Runnable delegate) {
            this.priority = priority;
            this.sequence = sequence;
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public int priority() {
            return priority;
        }

        @Override
        public long sequence() {
            return sequence;
        }

        @Override
        public void run() {
            delegate.run();
        }
    }

    private static final class PrioritizedFutureTask<V> extends FutureTask<V> implements OrderedEntry {
        private final int priority;
        private final long sequence;

        private PrioritizedFutureTask(int priority, long sequence, Runnable runnable, V result) {
            super(runnable, result);
            this.priority = priority;
            this.sequence = sequence;
        }

        private PrioritizedFutureTask(int priority, long sequence, Callable<V> callable) {
            super(callable);
            this.priority = priority;
            this.sequence = sequence;
        }

        @Override
        public int priority() {
            return priority;
        }

        @Override
        public long sequence() {
            return sequence;
        }
    }

    /** Bounded conversion permit gate that wakes waiting local-player conversions first. */
    static final class PermitGate {
        private final ReentrantLock lock = new ReentrantLock();
        private final ArrayDeque<Waiter> highWaiters = new ArrayDeque<>();
        private final ArrayDeque<Waiter> normalWaiters = new ArrayDeque<>();
        private int permits;

        private final class Waiter {
            final Condition condition = lock.newCondition();
            boolean granted;
        }

        PermitGate(int permits) {
            if (permits <= 0) {
                throw new IllegalArgumentException("Permits must be positive");
            }
            this.permits = permits;
        }

        void acquire(boolean highPriority) throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            lock.lock();
            try {
                if (permits > 0 && highWaiters.isEmpty()
                        && (highPriority || normalWaiters.isEmpty())) {
                    permits--;
                    return;
                }
                ArrayDeque<Waiter> queue = highPriority ? highWaiters : normalWaiters;
                Waiter waiter = new Waiter();
                queue.addLast(waiter);
                try {
                    while (!waiter.granted) {
                        waiter.condition.await();
                    }
                } catch (InterruptedException interrupted) {
                    if (waiter.granted) {
                        releaseLocked();
                    } else {
                        queue.remove(waiter);
                    }
                    throw interrupted;
                }
            } finally {
                lock.unlock();
            }
        }

        void release() {
            lock.lock();
            try {
                releaseLocked();
            } finally {
                lock.unlock();
            }
        }

        int availablePermits() {
            lock.lock();
            try {
                return permits;
            } finally {
                lock.unlock();
            }
        }

        private void releaseLocked() {
            Waiter next = highWaiters.pollFirst();
            if (next == null) {
                next = normalWaiters.pollFirst();
            }
            if (next != null) {
                next.granted = true;
                next.condition.signal();
            } else {
                permits++;
            }
        }
    }
}
