# FencedLock CPU comparison

This comparison keeps the tuned workload and cluster configuration fixed: Hazelcast Enterprise 5.7.2, three CP members and workload groups, enabled CP persistence, a 100,000-commit snapshot threshold, ZGC, member/client response-thread bypass, 8 GiB member heaps, 12 GiB member memory limits, and two GCE clients offering 500 individual API calls/s each. Each trial runs for five minutes and excludes the first minute as warmup. Each thread owns 32 uncontended locks; 40 threads run per client.

The original Hazelcast container requests 4 CPUs and has no CPU limit. Its dedicated node has 8 vCPUs, and the JVM detects 8 processors. The reduced configuration requests and limits each Hazelcast container to 3 CPUs on the same node type. The Operator sidecar remains unchanged. This tests a CPU quota on the Hazelcast process, not replacement with a smaller VM or dedicated CPU pinning. GKE recreation and CP data deletion are unnecessary for this change.

## Reproduce

Apply the snapshot tuning profile using the repo terminal, then apply the CPU-only patch from the repository root:

```bash
ansible-playbook k8s/deploy.yaml -e @k8s/vars/snapshot-tuning.yml
kubectl --kubeconfig k8s/.kubeconfig -n simu-cp patch hazelcast hz-cp --type=merge --patch-file=k8s/patches/hazelcast-3cpu.json
kubectl --kubeconfig k8s/.kubeconfig -n simu-cp rollout status statefulset/hz-cp
```

The CPU patch causes a rolling restart. List the new member addresses with `kubectl --kubeconfig k8s/.kubeconfig -n simu-cp get pods -o wide` and update the three `<address>` entries in the generated `k8s/client-hazelcast.xml` before starting new Simulator clients if pod IPs changed. Keep port `5701` on each address. Run the 3-CPU scenario from `k8s/` in the Simulator terminal:

```bash
perftest run fencedlock-cpu-comparison.yaml --pattern '^cpu-3vcpu'
```

Use `--pattern '^cpu-current'` with the original allocation for the matching control. Run these separately: the scenario file does not change Kubernetes resources itself.

Restore the original CPU allocation before using the standard deployment workflow again:

```bash
kubectl --kubeconfig k8s/.kubeconfig -n simu-cp patch hazelcast hz-cp --type=merge --patch-file=k8s/patches/hazelcast-default-cpu.json
kubectl --kubeconfig k8s/.kubeconfig -n simu-cp rollout status statefulset/hz-cp
```

These patches change only CPU request/limit fields. They preserve memory, heap, node placement, CP settings, and workload. Apply them after deployment, since the standard Ansible configuration requests 4 CPUs. The original setup must be restored before redeployment to avoid retaining a 3-CPU limit alongside a 4-CPU request.

## Results — 2 November 2026

Values below are milliseconds, shown as **lock / unlock**. All rows use the same best tuning configuration found in the earlier experiments: three workload CP groups, 100,000-commit snapshot threshold, ZGC, and response-thread bypass. “Best prior reference” retains the earlier complete five-minute 100,000-commit trial with the lowest p99.9 among the matched long trials (p95 was approximately 2.5 ms); percentiles are not selected independently from different runs. The two fresh runs provide the direct CPU comparison.

| Setup | p50 | p95 | p99 | p99.9 |
|---|---:|---:|---:|---:|
| Current: best prior five-minute reference | 1.35 / 1.35 | 2.50 / 2.51 | 3.55 / 3.54 | 7.37 / 8.27 |
| Current: fresh matched control | 1.36 / 1.36 | 2.52 / 2.54 | 3.69 / 3.69 | 8.78 / 10.05 |
| 3-vCPU limit: matched trial | 1.33 / 1.33 | 2.42 / 2.42 | 3.72 / 3.70 | 9.99 / 9.20 |

Both fresh configurations sustained approximately 1,000 total API calls/s and passed local/global verification and teardown. The 3-vCPU configuration measured approximately 2.42 ms p95, compared with 2.52–2.54 ms in the fresh control. P99 was essentially unchanged around 3.7 ms; p99.9 remained around 9–10 ms, with mixed differences between lock and unlock. The 1 ms p95 goal was not reached. This is one sequential CPU comparison on a reused cluster; the small p95 difference should not be interpreted as proof that limiting CPUs improves performance. The earlier reference and fresh control illustrate run-to-run tail variation.

The 3-vCPU limit was checked on all three member containers. The cgroup quota was `300000 100000` (three CPU-seconds per second), and the JVM detected three processors. Sampled member CPU use was approximately 0.17–0.30 cores per member. All three members accumulated zero additional throttled periods between the post-warmup sample (approximately 1m45s into the run) and the final post-run sample. Startup throttling existed before the benchmark and was excluded from that counter comparison. At this offered load, CPU capacity did not appear to be the limiting factor; maximum throughput, competing co-tenants and production contention were not tested.

After testing, the original CPU allocation was restored: 4 CPUs requested, no CPU limit, eight JVM-visible processors on the existing eight-vCPU nodes. The snapshot/JVM tuning configuration and persisted CP data were retained. The generated client seed addresses were refreshed after the rolling restart. Use the saved CPU patches to reproduce the reduced allocation; the node VM sizes and cloud infrastructure were not changed.

[Raw comparison data](fencedlock-cpu-comparison.csv) contains run labels, sample counts, and report locations. Simulator's short report-duration calculation slightly inflates its reported throughput; the coordinator's per-second observations verify the offered 1,000 calls/s rate, as explained in the [tuning notes](fencedlock-tuning.md).
