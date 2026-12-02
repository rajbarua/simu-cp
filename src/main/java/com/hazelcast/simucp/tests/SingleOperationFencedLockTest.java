package com.hazelcast.simucp.tests;

import com.hazelcast.cp.CPSubsystem;
import com.hazelcast.cp.lock.FencedLock;
import com.hazelcast.simulator.hz.HazelcastTest;
import com.hazelcast.simulator.probes.LatencyProbe;
import com.hazelcast.simulator.test.BaseThreadState;
import com.hazelcast.simulator.test.annotations.AfterRun;
import com.hazelcast.simulator.test.annotations.BeforeRun;
import com.hazelcast.simulator.test.annotations.Setup;
import com.hazelcast.simulator.test.annotations.Teardown;
import com.hazelcast.simulator.test.annotations.TimeStep;
import com.hazelcast.simulator.test.annotations.Verify;

import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** One synchronous API call per step, using an uncontended pool owned by each timestep thread. */
public class SingleOperationFencedLockTest extends HazelcastTest {
    public int locksPerThread = 32;
    public int cpGroupCount = 1;

    private final ConcurrentLinkedQueue<ThreadState> states = new ConcurrentLinkedQueue<>();
    private final AtomicInteger nextThread = new AtomicInteger();
    private CPSubsystem cp;
    private String lockPrefix;
    private LatencyProbe lockProbe;
    private LatencyProbe unlockProbe;

    @Setup
    public void setup() {
        if (locksPerThread < 1 || cpGroupCount < 1) {
            throw new IllegalArgumentException("locksPerThread and cpGroupCount must be positive");
        }
        cp = targetInstance.getCPSubsystem();
        lockPrefix = "single-op-lock-" + UUID.randomUUID() + "-";
        // Simulator already counts timestep iterations as throughput.
        lockProbe = testContext.getLatencyProbe("lock", false);
        unlockProbe = testContext.getLatencyProbe("unlock", false);
    }

    @BeforeRun
    public void beforeRun(ThreadState state) {
        state.pool = new FencedLock[locksPerThread];
        states.add(state);
        int threadIndex = nextThread.getAndIncrement();
        String prefix = lockPrefix + threadIndex + "-";
        try {
            for (int i = 0; i < state.pool.length; i++) {
                // Group names are shared across clients; each lock name remains unique.
                String group = cpGroupCount == 1 ? ""
                        : "@simu-cp-lock-" + ((threadIndex * (long) locksPerThread + i) % cpGroupCount);
                FencedLock lock = cp.getLock(prefix + i + group);
                state.pool[i] = lock;
                // Materialize resources and initialize the CP session before measurement.
                lock.lock();
                lock.unlock();
            }
            state.initialHeld = locksPerThread / 2;
            for (int i = 0; i < state.initialHeld; i++) {
                state.pool[i].lock();
                state.held++;
            }
        } catch (RuntimeException | Error failure) {
            cleanupAfterFailure(state, failure);
            throw failure;
        }
    }

    @TimeStep
    public void step(ThreadState state, LatencyProbe unusedAutomaticProbe) {
        // Supplying a probe parameter disables the generated loop's automatic sample.
        // Named probes below time only the API call, after selection and before bookkeeping.
        try {
            boolean acquire = state.held == 0
                    || (state.held < state.pool.length && state.random.nextBoolean());
            if (acquire) {
                int index = state.held + state.randomInt(state.pool.length - state.held);
                FencedLock lock = state.pool[index];
                long started = System.nanoTime();
                lock.lock();
                long elapsed = System.nanoTime() - started;
                state.swap(index, state.held);
                state.held++;
                state.lockOperations++;
                lockProbe.recordValue(elapsed);
            } else {
                int index = state.randomInt(state.held);
                FencedLock lock = state.pool[index];
                long started = System.nanoTime();
                lock.unlock();
                long elapsed = System.nanoTime() - started;
                state.held--;
                state.swap(index, state.held);
                state.unlockOperations++;
                unlockProbe.recordValue(elapsed);
            }
        } catch (RuntimeException | Error failure) {
            // AfterRun is skipped by Simulator when a timestep throws.
            cleanupAfterFailure(state, failure);
            throw failure;
        }
    }

    @AfterRun
    public void afterRun(ThreadState state) {
        // This hook runs on the owning timestep thread, outside recorded iterations.
        RuntimeException failure = null;
        while (state.held > 0) {
            FencedLock lock = state.pool[--state.held];
            try {
                lock.unlock();
                state.cleanupUnlocks++;
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void cleanupAfterFailure(ThreadState state, Throwable failure) {
        try {
            afterRun(state);
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure != cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    @Verify
    public void verify() {
        long operations = 0;
        for (ThreadState state : states) {
            if (state.held != 0 || state.initialHeld + state.lockOperations
                    != state.unlockOperations + state.cleanupUnlocks) {
                throw new IllegalStateException("Lock/unlock accounting mismatch or locks remain held");
            }
            operations += state.lockOperations + state.unlockOperations;
        }
        if (operations == 0) {
            throw new IllegalStateException("No lock or unlock operations completed");
        }
    }

    @Teardown
    public void teardown() {
        RuntimeException failure = null;
        for (ThreadState state : states) {
            for (FencedLock lock : state.pool) {
                if (lock == null) {
                    continue;
                }
                try {
                    lock.destroy();
                } catch (RuntimeException e) {
                    if (failure == null) {
                        failure = e;
                    } else if (failure != e) {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
        states.clear();
        if (failure != null) {
            throw failure;
        }
    }

    public class ThreadState extends BaseThreadState {
        // [0, held) contains owned locks; the remainder is free. Swaps keep both sets dense.
        FencedLock[] pool;
        int held;
        int initialHeld;
        long lockOperations;
        long unlockOperations;
        long cleanupUnlocks;

        void swap(int first, int second) {
            FencedLock lock = pool[first];
            pool[first] = pool[second];
            pool[second] = lock;
        }
    }
}
