# FencedLock tuning on GKE

Target: 1,000 individual API calls/s in total, approximately 500 locks and 500 unlocks. Each of two GCE clients offers 500 calls/s. Latency measures the synchronous API call only, excluding Simulator scheduling delay and pool bookkeeping.

The deployment uses Hazelcast Enterprise 5.7.2, three CP members with group size three, CP persistence on 50 GiB `premium-rwo` disks, and one `c2-standard-8` workload node per member in `asia-south1-a`. Each member has an 8 GiB heap. Clients use `c2-standard-4` VMs, a 2 GiB heap, and direct CP-leader routing over private addresses. Each thread owns a pool of 32 pre-created locks; the operation mix is bounded random lock/unlock selection.

## Reproduce the workload comparisons

The initial workload sweep used the normal member runtime (G1 and two response threads). If a tuning profile is active, first run `ansible-playbook k8s/deploy.yaml` without an extra-vars profile in the repo terminal to restore that baseline. Build and install the local extension as described in the README, then run from `k8s/` in the Simulator environment:

```bash
inventory install simulator --hosts loadgenerators
perftest run fencedlock-tuning.yaml
```

These initial comparisons use 75-second runs and discard the first 15 seconds when producing latency reports. `cpGroupCount: 1` uses the DEFAULT CP group; larger counts use shared group names `simu-cp-lock-0` through `simu-cp-lock-N`. This changes the number of consensus groups, not the three-member replication/quorum size. The cluster is reused between trials; CP metadata and destroyed-object records therefore accumulate. Short-run tail percentiles are exploratory and can vary with GC, snapshots, and host scheduling.

Simulator's short-run report throughput is slightly higher than the offered rate because the reported duration spans histogram sample timestamps. The coordinator's per-second throughput is used to check the offered 1,000 calls/s target; report percentile values are used directly. The empty `.step` histogram is unused; read the `.lock` and `.unlock` rows.

## Diagnostics

At the target load, member CPU use was low, with no cgroup CPU throttling. TCP handshakes from a client to all three members had approximately 0.10 ms median and 0.12–0.13 ms p95 latency. This is a network baseline, not a measurement of the complete Hazelcast protocol path. Member logs included 23–30 ms G1 young-generation pauses. These observations suggest investigating storage and JVM scheduling/GC alongside group sharding; they do not isolate a single cause of every outlier.

## Member runtime profile

`k8s/vars/low-latency.yml` selects ZGC and `hazelcast.operation.response.thread.count: "0"`, which handles internal responses on I/O threads. It leaves CP group size, persistence, heap, storage and node sizes unchanged. Apply it from the repository root in the repo terminal:

```bash
ansible-playbook k8s/deploy.yaml -e @k8s/vars/low-latency.yml
```

This performs a rolling member restart and refreshes the generated client seed addresses. Reuse the same override when redeploying this profile. Deploying without the override restores the normal JVM arguments and two member response threads. Client response-thread bypass is selected separately by `-Dhazelcast.client.response.thread.count=0` in a scenario's `client_args`.

The 1 MiB `hazelcast.cp.disk.output.buffer.size` experiment used a JVM system property; the default is 16 KiB in the tested Hazelcast build. It was restored after the isolated trial because that single short run did not establish a clear benefit over the simpler configurations.

[Hazelcast system-property documentation](https://docs.hazelcast.com/hazelcast/5.7/system-properties) describes response-thread bypass. [Java client properties](https://docs.hazelcast.com/hazelcast/5.7/clients/java#client-system-properties) describe the corresponding client option. [CP configuration](https://docs.hazelcast.com/hazelcast/5.7/cp-subsystem/configuration) documents Raft configuration and persistence; this experiment did not reduce quorum size, disable persistence, or lower failure-detection timeouts.

## Results — 2 November 2026

The initial nine live trials completed successfully, including their local/global verification and teardown phases. All used the same 1,000 API calls/s offered load, three CP members, group size three, and enabled CP persistence. Values below are milliseconds, shown as **lock / unlock**. The first eight trials ran for 75 seconds with 15 seconds excluded as warmup. The final confirmation ran for 300 seconds with 60 seconds excluded (about 120,000 recorded calls of each type).

| Configuration | p50 | p95 | p99 | p99.9 |
|---|---:|---:|---:|---:|
| 1 group, 40 threads, baseline | 1.76 / 1.76 | 2.88 / 2.86 | 7.80 / 7.63 | 26.23 / 27.72 |
| 2 groups, 40 threads | 1.44 / 1.44 | 2.65 / 2.67 | 5.38 / 5.10 | 18.02 / 19.01 |
| 3 groups, 40 threads | 1.40 / 1.40 | 2.57 / 2.55 | 4.24 / 4.20 | 15.28 / 16.55 |
| 6 groups, 40 threads | 1.35 / 1.35 | 2.73 / 2.72 | 4.68 / 5.18 | 26.85 / 22.43 |
| 3 groups, 4 threads | 1.37 / 1.37 | 2.55 / 2.56 | 4.63 / 4.73 | 18.97 / 20.04 |
| 1 group, 4 threads | 1.68 / 1.69 | 2.68 / 2.67 | 4.04 / 3.96 | 7.79 / 7.44 |
| 3 groups, 40 threads, client response bypass | 1.39 / 1.39 | 2.49 / 2.49 | 3.40 / 3.38 | 8.09 / 7.25 |
| 3 groups, 40 threads, 1 MiB CP buffer | 1.37 / 1.37 | 2.46 / 2.48 | 3.43 / 3.55 | 8.57 / 8.95 |
| 3 groups, 40 threads, ZGC + member/client response bypass (5 min) | 1.37 / 1.37 | 2.50 / 2.48 | 3.40 / 3.40 | 8.92 / 9.12 |

The confirmation measured approximately **2.5 ms p95**, **3.4 ms p99**, and **9 ms p99.9** for both operations. The 1 ms p95 target was not achieved on this deployment. Relative to the initial same-load baseline, the final configuration measured about 13% lower p95 and roughly two-thirds lower p99.9. This is an observed configuration comparison, not a causal attribution to an individual setting or a production SLA. Six groups did not beat three; fewer client threads did not materially lower p95.

The final tested configuration uses three workload CP groups, 40 threads per client, client response-thread bypass, and the optional member ZGC/response-bypass profile. The larger CP buffer was not retained. After those trials, the cluster used the tested optional member profile; `k8s/single-operation-fencedlock.yaml` now matches its workload settings. All three members and Management Center were healthy after the tests. Default deployment settings continue to select the normal member JVM and two response threads.

The remaining latency was not isolated to a single cause. Multi-millisecond outliers persisted with ZGC, so GC alone does not explain them. Storage/replication latency and snapshot or scheduling effects remain candidates for a separate investigation. No hardware changes or reduced durability/consistency guarantees were used to obtain these results. This is an uncontended-lock workload; contention and failover performance were not tested.

[Raw comparison values](fencedlock-tuning-results.csv) retain run labels for locating the full local reports under `k8s/runs/<scenario>/<run_label>/report/report.html`. The final report is `k8s/runs/tuning-zgc-r0-g3-t40-1k-confirm/02-11-2026_19-13-24/report/report.html`.

## Less frequent Raft snapshots

The CP snapshot trigger is a commit-count threshold, not a wall-clock timer: `commit-index-advance-count-to-snapshot` defaults to 10,000 in Hazelcast 5.7.2. The follow-up experiment increases it to 100,000 committed entries per CP group. At approximately 333 API calls/s per group, the operation-only estimate changes from roughly 30 seconds to roughly 300 seconds between snapshots; initialization, session traffic and existing commit positions also affect the actual timing. Per-operation persistence and the three-member quorum remain enabled.

Apply the profile from the repository root in the repo terminal:

```bash
ansible-playbook k8s/deploy.yaml -e @k8s/vars/snapshot-tuning.yml
```

This profile includes ZGC and member response-thread bypass. The workload remains `k8s/single-operation-fencedlock.yaml`: three groups, 40 threads per client, client response-thread bypass, and 1,000 individual API calls/s total.

Operator 5.20 ignores a custom ConfigMap's Raft settings when its own `cpSubsystem` configuration is present; this was verified on a restarted member before benchmarking. The profile therefore uses Hazelcast's documented `-Dhz.cp-subsystem.*` configuration overrides after the Operator generates the member configuration. Overriding a CP setting can reset the rest of that block to defaults, so the template explicitly preserves the Operator's CP member count, group size, enabled persistence, `/data/cp-data` directory and 900-second load timeout. If the CP block is extended, these overrides must be updated together. Java tests compare the complete loaded CP configuration and advanced networking before and after the override. Each member's startup log confirms recognition of the new threshold and the preserved CP settings.

Larger thresholds retain more Raft log entries in memory and on disk between snapshots and can increase recovery/replay work. The benchmark also records Raft log-file rotation so that a successful experiment is distinguished from an ignored configuration setting.

### Snapshot comparison results

Both rows below used five-minute runs with the first minute excluded, the same 1,000 total API calls/s load, three groups, 40 threads per client, ZGC, and member/client response bypass. Values are milliseconds, **lock / unlock**.

| Snapshot commit threshold | p95 | p99 | p99.9 |
|---|---:|---:|---:|
| 10,000 (previous confirmation) | 2.50 / 2.48 | 3.40 / 3.40 | 8.92 / 9.12 |
| 100,000 | 2.50 / 2.51 | 3.55 / 3.54 | 7.37 / 8.27 |

The higher threshold did not improve p95: it remained approximately 2.5 ms, above the 1 ms goal. P99 was slightly higher; p99.9 was lower in this one comparison (roughly 17% for lock and 9% for unlock). These are sequential trials on a reused cluster, so the smaller tail differences are not proof of a repeatable improvement.

The setting was verified operationally, not just by inspecting JVM arguments. Startup logs on all three members recognized the 100,000-entry override together with the preserved CP persistence and topology settings. On one replica containing all three workload groups, each Raft log filename advanced by exactly 100,000 entries. Their filesystem creation times were 19:46:16–19:46:20 IST, inside the measured window of 19:42:43–19:46:43 IST. Each active group therefore took a snapshot during the measured run. Before rotation, the three observed log files had grown to approximately 15–16 MB each; after rotation they were approximately 2 MB each.

The experiment passed local/global verification and teardown. The cluster is left at the 100,000-entry threshold using the optional `k8s/vars/snapshot-tuning.yml` profile, with persistence enabled and all three members healthy. Use `k8s/vars/low-latency.yml` instead to return to the previous 10,000-entry threshold while retaining ZGC and response bypass. Both profiles roll the members and refresh the generated client addresses.

The snapshot report is `k8s/runs/tuning-snapshot-100k-g3-1k/02-11-2026_19-41-17/report/report.html`; its raw values are included in the comparison CSV.

The follow-up [CPU allocation comparison](fencedlock-cpu-comparison.md) measures the tuned configuration with the original CPU allocation and a hard 3-vCPU member limit.
