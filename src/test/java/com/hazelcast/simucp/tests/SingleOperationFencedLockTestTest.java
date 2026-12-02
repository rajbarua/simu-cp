package com.hazelcast.simucp.tests;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.cp.CPSubsystem;
import com.hazelcast.cp.lock.FencedLock;
import com.hazelcast.simulator.probes.LatencyProbe;
import com.hazelcast.simulator.test.TestContext;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class SingleOperationFencedLockTestTest {
    @Test
    public void eachStepMakesOneCallAndRecordsTheActualOperation() {
        Fixture fixture = new Fixture(8);
        var state = fixture.start();
        state.random.setSeed(123);
        long previous = fixture.apiCalls.get();
        for (int i = 0; i < 20_000; i++) {
            fixture.test.step(state, fixture.automatic);
            assertEquals(++previous, fixture.apiCalls.get());
            assertPoolOwnership(state, fixture);
        }
        assertEquals(state.lockOperations, fixture.lockProbe.count.get());
        assertEquals(state.unlockOperations, fixture.unlockProbe.count.get());
        assertEquals(0, fixture.automatic.count.get());
        assertFalse(fixture.lockProbe.includeInThroughput());
        assertFalse(fixture.unlockProbe.includeInThroughput());
        assertEquals(20_000, state.lockOperations + state.unlockOperations);
        assertTrue(Math.abs(state.lockOperations - state.unlockOperations) <= state.pool.length);
        fixture.test.afterRun(state);
        fixture.test.verify();
        fixture.test.teardown();
        assertTrue(fixture.locks.values().stream().allMatch(lock -> lock.destroyed));
    }

    @Test
    public void oneLockPoolForcesValidAlternationWithoutNoOpsOrReentrancy() {
        Fixture fixture = new Fixture(1);
        var state = fixture.start();
        for (int i = 0; i < 101; i++) {
            fixture.test.step(state, fixture.automatic);
            assertEquals((i + 1) % 2, state.held);
        }
        assertEquals(51, fixture.lockProbe.count.get());
        assertEquals(50, fixture.unlockProbe.count.get());
        fixture.test.afterRun(state);
        assertEquals(0, state.held);
        assertEquals(1, state.cleanupUnlocks);
        // Draining the held lock does not add a measured unlock sample.
        assertEquals(50, fixture.unlockProbe.count.get());
        fixture.test.verify();
        fixture.test.teardown();
    }

    @Test
    public void emptyAndFullPoolsNeverPerformAnInvalidOperation() {
        Fixture fixture = new Fixture(3);
        var state = fixture.start();
        for (int i = 0; i < 10_000; i++) {
            fixture.test.step(state, fixture.automatic);
        }
        assertPoolOwnership(state, fixture);
        fixture.test.afterRun(state);
        fixture.test.verify();
        fixture.test.teardown();
    }

    @Test
    public void poolsAreDisjointAcrossThreadsAndWorkersAndCleanedOnOwningThread() throws Exception {
        Fixture first = new Fixture(4);
        Fixture second = new Fixture(4);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            Fixture fixture = i % 2 == 0 ? first : second;
            threads[i] = new Thread(() -> {
                try {
                    start.await();
                    var state = fixture.start();
                    for (int step = 0; step < 2_000; step++) {
                        fixture.test.step(state, fixture.automatic);
                    }
                    fixture.test.afterRun(state);
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
            threads[i].start();
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join(10_000);
            assertFalse("Timestep thread did not finish", thread.isAlive());
        }
        assertTrue(failures.toString(), failures.isEmpty());
        assertEquals(16, first.locks.size());
        assertEquals(16, second.locks.size());
        Set<String> overlap = ConcurrentHashMap.newKeySet();
        overlap.addAll(first.locks.keySet());
        overlap.retainAll(second.locks.keySet());
        assertTrue(overlap.isEmpty());
        assertTrue(first.locks.values().stream().allMatch(lock -> lock.owner == null));
        assertTrue(second.locks.values().stream().allMatch(lock -> lock.owner == null));
        first.test.verify();
        second.test.verify();
        first.test.teardown();
        second.test.teardown();
    }

    @Test
    public void failedAcquireIsNotRecordedAndKnownHeldLocksAreDrained() {
        Fixture fixture = new Fixture(1);
        var state = fixture.start();
        RuntimeException failure = new IllegalStateException("acquire failed");
        fixture.locks.values().iterator().next().lockFailure = failure;
        assertSame(failure, assertThrows(RuntimeException.class, () -> fixture.test.step(state, fixture.automatic)));
        assertEquals(0, fixture.lockProbe.count.get());
        assertEquals(0, state.held);
        fixture.test.teardown();
    }

    @Test
    public void failedUnlockDoesNotRecordSuccessOrMaskTheOriginalFailure() {
        Fixture fixture = new Fixture(1);
        var state = fixture.start();
        fixture.test.step(state, fixture.automatic);
        RuntimeException failure = new IllegalStateException("release failed");
        fixture.locks.values().iterator().next().unlockFailure = failure;
        assertSame(failure, assertThrows(RuntimeException.class, () -> fixture.test.step(state, fixture.automatic)));
        assertEquals(0, fixture.unlockProbe.count.get());
        assertThrows(IllegalStateException.class, fixture.test::verify);
        fixture.test.teardown();
    }

    @Test
    public void afterRunAttemptsEveryHeldUnlockEvenIfOneFails() {
        Fixture fixture = new Fixture(4);
        var state = fixture.start();
        fixture.locks.get(state.pool[0].getName()).unlockFailure = new IllegalStateException("cleanup failed");
        long before = fixture.apiCalls.get();
        assertThrows(RuntimeException.class, () -> fixture.test.afterRun(state));
        assertEquals(before + 2, fixture.apiCalls.get());
        assertEquals(1, state.cleanupUnlocks);
        assertThrows(IllegalStateException.class, fixture.test::verify);
        fixture.test.teardown();
    }

    @Test
    public void setupRejectsInvalidPoolSizesAndVerifyRejectsAnEmptyRun() {
        Fixture fixture = new Fixture(1);
        fixture.test.locksPerThread = 0;
        assertThrows(IllegalArgumentException.class, fixture.test::setup);
        fixture.test.locksPerThread = -1;
        assertThrows(IllegalArgumentException.class, fixture.test::setup);
        assertThrows(IllegalStateException.class, fixture.test::verify);
    }

    @Test
    public void setupFailureStillLeavesCreatedResourcesAvailableForTeardown() {
        Fixture fixture = new Fixture(4);
        fixture.failCreationAt = 2;
        var state = fixture.test.new ThreadState();
        assertThrows(IllegalStateException.class, () -> fixture.test.beforeRun(state));
        fixture.test.teardown();
        assertEquals(2, fixture.locks.size());
        assertTrue(fixture.locks.values().stream().allMatch(lock -> lock.destroyed));
    }

    @Test
    public void shardsPrecreatedLocksAcrossTheRequestedSharedGroups() {
        for (int groups : new int[]{2, 3, 6}) {
            Fixture fixture = new Fixture(12);
            fixture.test.cpGroupCount = groups;
            var first = fixture.start();
            var second = fixture.start();
            for (int group = 0; group < groups; group++) {
                String suffix = "@simu-cp-lock-" + group;
                assertEquals(24 / groups, fixture.locks.keySet().stream().filter(name -> name.endsWith(suffix)).count());
            }
            for (int i = 0; i < 100; i++) {
                fixture.test.step(first, fixture.automatic);
                fixture.test.step(second, fixture.automatic);
            }
            fixture.test.afterRun(first);
            fixture.test.afterRun(second);
            fixture.test.verify();
            fixture.test.teardown();
        }
        Fixture fixture = new Fixture(1);
        fixture.test.cpGroupCount = 0;
        assertThrows(IllegalArgumentException.class, fixture.test::setup);
    }

    private static void assertPoolOwnership(SingleOperationFencedLockTest.ThreadState state, Fixture fixture) {
        for (int i = 0; i < state.pool.length; i++) {
            Thread owner = fixture.locks.get(state.pool[i].getName()).owner;
            assertEquals(i < state.held ? Thread.currentThread() : null, owner);
        }
    }

    static final class Fixture {
        final Map<String, LockHandler> locks = new ConcurrentHashMap<>();
        final AtomicLong apiCalls = new AtomicLong();
        final CountingProbe lockProbe = new CountingProbe();
        final CountingProbe unlockProbe = new CountingProbe();
        final CountingProbe automatic = new CountingProbe();
        final Harness test = new Harness();
        int failCreationAt = Integer.MAX_VALUE;

        Fixture(int poolSize) {
            CPSubsystem cp = proxy(CPSubsystem.class, (object, method, args) -> {
                if (!method.getName().equals("getLock")) {
                    throw new AssertionError("Unexpected CP call: " + method);
                }
                if (locks.size() >= failCreationAt) {
                    throw new IllegalStateException("proxy creation failed");
                }
                String name = (String) args[0];
                LockHandler handler = new LockHandler(name, apiCalls);
                assertNull("Lock names must be unique", locks.putIfAbsent(name, handler));
                return proxy(FencedLock.class, handler);
            });
            HazelcastInstance instance = proxy(HazelcastInstance.class, (object, method, args) -> {
                if (method.getName().equals("getCPSubsystem")) {
                    return cp;
                }
                throw new AssertionError("Unexpected Hazelcast call: " + method);
            });
            TestContext context = proxy(TestContext.class, (object, method, args) -> {
                if (method.getName().equals("getLatencyProbe")) {
                    assertEquals(false, args[1]);
                    return args[0].equals("lock") ? lockProbe : unlockProbe;
                }
                throw new AssertionError("Unexpected test-context call: " + method);
            });
            test.inject(instance, context);
            test.locksPerThread = poolSize;
            test.setup();
        }

        SingleOperationFencedLockTest.ThreadState start() {
            var state = test.new ThreadState();
            test.beforeRun(state);
            return state;
        }
    }

    static final class Harness extends SingleOperationFencedLockTest {
        void inject(HazelcastInstance instance, TestContext context) {
            targetInstance = instance;
            testContext = context;
        }
    }

    static final class LockHandler implements InvocationHandler {
        final String name;
        final AtomicLong apiCalls;
        volatile Thread owner;
        volatile boolean destroyed;
        RuntimeException lockFailure;
        RuntimeException unlockFailure;

        LockHandler(String name, AtomicLong apiCalls) {
            this.name = name;
            this.apiCalls = apiCalls;
        }

        public Object invoke(Object object, Method method, Object[] args) {
            switch (method.getName()) {
                case "lock":
                    apiCalls.incrementAndGet();
                    if (lockFailure != null) {
                        throw lockFailure;
                    }
                    assertNull("Unexpected reentrant or contended acquisition", owner);
                    owner = Thread.currentThread();
                    return null;
                case "unlock":
                    apiCalls.incrementAndGet();
                    assertSame("Unlock must run on the owning thread", owner, Thread.currentThread());
                    if (unlockFailure != null) {
                        throw unlockFailure;
                    }
                    owner = null;
                    return null;
                case "getName":
                    return name;
                case "destroy":
                    owner = null;
                    destroyed = true;
                    return null;
                default:
                    throw new AssertionError("Unexpected lock call: " + method);
            }
        }
    }

    static final class CountingProbe implements LatencyProbe {
        final AtomicLong count = new AtomicLong();
        public boolean includeInThroughput() { return false; }
        public void recordValue(long nanos) {
            assertTrue(nanos >= 0);
            count.incrementAndGet();
        }
        public void done(long started) { throw new AssertionError("Use explicit API-call duration"); }
        public void reset() { count.set(0); }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
