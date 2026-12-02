package com.hazelcast.simucp.tests;

import com.hazelcast.config.Config;
import com.hazelcast.config.cp.CPSubsystemConfig;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class SnapshotConfigurationTest {
    @Test
    public void snapshotOverridesPreserveTheEntirePersistentCpConfiguration() {
        String yaml = """
                hazelcast:
                  cluster-name: hz-cp
                  advanced-network:
                    enabled: true
                    member-server-socket-endpoint-config:
                      port:
                        port: 5702
                    client-server-socket-endpoint-config:
                      port:
                        port: 5701
                  cp-subsystem:
                    cp-member-count: 3
                    group-size: 3
                    persistence-enabled: true
                    base-dir: /data/cp-data
                    data-load-timeout-seconds: 900
                  properties:
                    hazelcast.phone.home.enabled: "false"
                """;
        Config baseline = Config.loadFromString(yaml);
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("hz.cp-subsystem.cp-member-count", "3");
        overrides.put("hz.cp-subsystem.group-size", "3");
        overrides.put("hz.cp-subsystem.persistence-enabled", "true");
        overrides.put("hz.cp-subsystem.base-dir", "/data/cp-data");
        overrides.put("hz.cp-subsystem.data-load-timeout-seconds", "900");
        String threshold = "hz.cp-subsystem.raft-algorithm.commit-index-advance-count-to-snapshot";
        overrides.put(threshold, "100000");
        Map<String, String> saved = new LinkedHashMap<>();
        for (String key : overrides.keySet()) {
            saved.put(key, System.getProperty(key));
        }
        try {
            for (int count : new int[]{10000, 100000, 1000000}) {
                overrides.put(threshold, Integer.toString(count));
                overrides.forEach(System::setProperty);
                Config configured = Config.loadFromString(yaml);
                CPSubsystemConfig expected = new CPSubsystemConfig(baseline.getCPSubsystemConfig());
                expected.getRaftAlgorithmConfig().setCommitIndexAdvanceCountToSnapshot(count);
                assertEquals(expected, configured.getCPSubsystemConfig());
                assertEquals(baseline.getClusterName(), configured.getClusterName());
                assertEquals(baseline.getProperties(), configured.getProperties());
                assertEquals(baseline.getAdvancedNetworkConfig(), configured.getAdvancedNetworkConfig());
            }
        } finally {
            saved.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }
}
