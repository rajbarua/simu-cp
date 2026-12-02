package com.hazelcast.simulator.worker.testcontainer;

import com.hazelcast.simucp.tests.SingleOperationFencedLockTest;
import com.hazelcast.simulator.common.TestCase;
import com.hazelcast.simulator.probes.impl.HdrLatencyProbe;
import com.hazelcast.simulator.worker.metronome.EmptyMetronome;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** Exercise the actual Simulator code generator against the extension's hooks and signatures. */
public class SingleOperationLoopTest {
    @Test
    public void simulatorCompilesLoopWithoutAddingAnAutomaticLatencySample() throws Exception {
        String oldDirectory = System.getProperty("user.dir.test");
        String oldClasspath = System.getProperty("java.class.path");
        Path directory = Path.of("target", "simulator-compatibility").toAbsolutePath();
        Files.createDirectories(directory);
        try {
            System.setProperty("user.dir.test", directory.toString());
            System.setProperty("java.class.path", System.getProperty("surefire.test.class.path", oldClasspath));
            TimeStepModel model = new TimeStepModel(SingleOperationFencedLockTest.class,
                    new PropertyBinding(new TestCase("singleOperation")));
            assertEquals(SingleOperationFencedLockTest.ThreadState.class, model.getThreadStateClass(""));
            assertEquals(1, model.getBeforeRunMethods("").size());
            assertEquals(1, model.getAfterRunMethods("").size());
            Class<?> loop = new TimeStepLoopCodeGenerator().compile("", "", model,
                    EmptyMetronome.class, HdrLatencyProbe.class, 0, 0, true, false);
            assertTrue(TimeStepLoop.class.isAssignableFrom(loop));
            assertNotNull(loop.getConstructor(SingleOperationFencedLockTest.class, TimeStepModel.class, String.class)
                    .newInstance(new SingleOperationFencedLockTest(), model, ""));
            String generated = Files.readString(directory.resolve("timestep-loop-classes/SingleOperationFencedLockTestLoop.java"));
            assertTrue(generated.contains("testInstance.step("));
            assertFalse(generated.contains("stepProbe.recordValue("));
        } finally {
            if (oldDirectory == null) {
                System.clearProperty("user.dir.test");
            } else {
                System.setProperty("user.dir.test", oldDirectory);
            }
            System.setProperty("java.class.path", oldClasspath);
        }
    }
}
