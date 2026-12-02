# Hazelcast Simulator Scenarios (CP)

Benchmark the Hazelcast CP Subsystem using [Hazelcast Simulator](https://github.com/rajbarua/hazelcast-simulator). Choose GKE with GCE load generators or AWS EC2 for your deployment. Run the commands below from the repository root unless instructed otherwise.

## Simulator setup

Use the [rajbarua/hazelcast-simulator fork](https://github.com/rajbarua/hazelcast-simulator), checked out alongside this repository. Install Python 3.11, JDK 17 or newer, Maven, Terraform, and rsync, then, in the **Simulator terminal**, build Simulator using its pinned dependencies:

```bash
git clone https://github.com/rajbarua/hazelcast-simulator.git ../hazelcast-simulator
python3.11 -m venv ../hazelcast-simulator/.venv
source ../hazelcast-simulator/.venv/bin/activate
python -m pip install -r ../hazelcast-simulator/requirements.txt
(cd ../hazelcast-simulator && ./build)
export SIMULATOR_HOME="$(cd ../hazelcast-simulator && pwd)"
export PATH="$SIMULATOR_HOME/bin:$PATH"
```

If Simulator is already installed, reuse its Python 3.11 environment and build. Keep its pinned dependencies unchanged. Simulator's `inventory` and `perftest` commands use `python3` from `PATH`, so activate its environment before running them. Persist `SIMULATOR_HOME` and the Simulator `bin` path in your shell configuration for subsequent sessions.

Use two terminals for the workflows below:

- **Simulator terminal:** keep Simulator's Python 3.11 environment active and run `inventory` and `perftest` here.
- **Repo terminal:** work from the `simu-cp` root and use its separate Python 3.13 environment for GKE provisioning and local checks.

Keep the repo terminal's `.venv` active for GKE commands and the Simulator terminal's Python 3.11 environment active for benchmark commands. Keep their dependency installations separate.

## GKE

The Hazelcast Platform Operator manages Hazelcast Enterprise and Management Center on GKE, with Simulator clients on Ubuntu GCE VMs in the same VPC.

The defaults are three CP members on three `c2-standard-8` workload nodes, a separate `c2-standard-4` Management Center node, and two `c2-standard-4` client VMs in `asia-south1-a`. GKE also creates its initial default node. Each member uses an 8 GiB heap inside a 12 GiB container and a 50 GiB `premium-rwo` CP volume. The deployment uses [Hazelcast Enterprise 5.7.2](https://docs.hazelcast.com/hazelcast/5.7/release-notes/enterprise#572), Operator 5.20.0, and Management Center 5.11.0. The member image and Simulator clients both use Hazelcast 5.7.2.

CP persistence is required for [supported CP deployments on Kubernetes](https://docs.hazelcast.com/hazelcast/5.7/cp-subsystem/cp-subsystem#kubernetes). Member count and CP group size must match; use 3, 5, or 7 and set `initial_node_count` accordingly before initial deployment. Do not dynamically resize an existing CP deployment or reuse its volumes for a different topology.

Operator 5.20 supports [Kubernetes 1.26–1.35](https://docs.hazelcast.com/operator/5.20/#supported-versions). The deployment pins a supported GKE version in `gke_version` and rejects unsupported existing clusters before changing workloads. An existing GKE 1.36 cluster needs a supported replacement; the playbook does not attempt a control-plane downgrade.

### Prerequisites

Install Python 3.13, `gcloud`, `gke-gcloud-auth-plugin`, `kubectl`, and Helm 3. In the **repo terminal**, create the GKE controller environment and install its Python packages and Ansible collections:

```bash
python3.13 -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
ansible-galaxy collection install -r k8s/requirements.yml -p .venv/collections
```

`requirements.txt` contains the GKE controller and local-check dependencies. The root `ansible.cfg` uses a local inventory for provisioning, the built-in YAML output formatter, and Ansible collections installed in this environment. Simulator uses its generated inventory when installing Java and Simulator on the VMs. The GKE playbooks run local cloud modules with the controller's Python interpreter.

Use a GCP project with billing, Compute Engine and Kubernetes Engine APIs enabled, sufficient C2/SSD/IP quotas, and a service account authorized to manage the cluster, network, VMs and Kubernetes workloads. The default service-account key is `~/gcp/credentials.json`. An SSH key pair must exist at `~/.ssh/id_ed25519` and `~/.ssh/id_ed25519.pub`. Override these paths in `k8s/vars/main.yml` or with Ansible extra variables.

### Deploy and run

In the **repo terminal**, review `k8s/vars/main.yml`, then set the project, coordinator's public IPv4 CIDR, and Enterprise license. The license can alternatively be read from `~/hazelcast/demo.license`. SSH and Simulator agent access is restricted to the coordinator CIDR and VPC subnet. Hazelcast members use private pod addresses that are reachable from the GCE clients in the same VPC; no member load balancers are created. Management Center has a public load balancer restricted to `SIMULATOR_ADMIN_SOURCE_CIDR`. The Operator uses its internal ClusterIP service for member discovery.

```bash
export GCP_PROJECT_ID=your-project-id
# On the machine/network that will run Simulator, find its public IPv4:
# curl -4 https://checkip.amazonaws.com
# Replace the example address below with that IP, keeping /32 for a single host.
export SIMULATOR_ADMIN_SOURCE_CIDR="$(curl -4 -s https://checkip.amazonaws.com)/32"
# Set HAZELCAST_LICENSE_KEY securely, or provide the license file described above.
ansible-playbook k8s/deploy.yaml
```

If you use a VPN, determine the public IP while connected to the VPN you will use for the benchmark. If your public IP changes, update `SIMULATOR_ADMIN_SOURCE_CIDR` and rerun the deployment to update the firewall.

The deployment prints commands for connecting `kubectl` to the cluster. In the **repo terminal**, run these from the repository root:

```bash
export KUBECONFIG="$PWD/k8s/.kubeconfig"
kubectl config set-context --current --namespace=simu-cp
kubectl get pods
kubectl get services
```

Use your configured namespace if it differs from `simu-cp`. The playbook's `KUBECONFIG` setting applies only to its own tasks; export it in each terminal where you want to use `kubectl`. These commands select the project-specific configuration and set its default namespace.

Once deployment completes, run the following from the `simu-cp` root in the **Simulator terminal**:

```bash
source ../hazelcast-simulator/.venv/bin/activate
cd k8s
inventory install java --hosts loadgenerators
inventory install simulator --hosts loadgenerators
perftest run sanity-tests.yaml
perftest run tests.yaml
```

Run Simulator from `k8s/`: deployment generates `inventory.yaml` with the VM addresses and `client-hazelcast.xml` with every private member pod address there. Rerun deployment to refresh these seed addresses if the member pods are replaced before starting new Simulator clients. The generated files are ignored by Git. The AWS workflow uses the configuration in the repository root. Use the same deployment overrides when rerunning or cleaning up. Ansible and Helm use `k8s/.kubeconfig`, leaving the controller's default Kubernetes context unchanged.

The smoke test exercises CP reference reads/writes. The benchmark suite covers AtomicLong read/increment/set, 128 KiB AtomicReference set/CAS, and contended/uncontended FencedLock. All scenarios use `node_count: 0`: the Operator owns member lifecycle. Only the lock test uses one thread per client, as required by its uncontended-lock implementation. Verification is disabled for the AtomicLong scenario because the current Simulator verifier sums names prefixed with the test name, while its counters use `ref-*`, and its mixed-operation accounting does not verify final counter values. The other scenarios enable the checks supplied by Simulator; the reference test itself has no final-state verifier.

AtomicReference scenarios configure payload size in bytes using `valueSize`. The GKE suite excludes `alter` operations because their Simulator lambda classes are not installed in the stock member image. The AWS scenarios use their own Hazelcast versions and parameters; they have not been validated against 5.7.

The deployment prints the public Management Center URL. You can also find it in the **repo terminal**:

```bash
kubectl -n simu-cp get service hz-cp-mancenter-public
```

Open `http://<EXTERNAL-IP>:8080` from the administrator IP allowed by `SIMULATOR_ADMIN_SOURCE_CIDR`. The Operator's `ManagementCenter` resource uses a ClusterIP service internally; a separate `hz-cp-mancenter-public` service supplies the IP allowlist, which the Operator's Management Center API does not expose. Members have no public or per-member load-balancer services.

### Single-operation FencedLock benchmark

`k8s/single-operation-fencedlock.yaml` uses this repository's `SingleOperationFencedLockTest`. Each measured step makes exactly one synchronous `lock()` or `unlock()` call. The `lock` and `unlock` latency probes report their respective API-call durations; total throughput counts calls, so no multiplication or latency division is needed.

Each thread pre-creates a private pool of 32 locks and starts with half held. It selects lock/unlock with equal probability when both are possible, forces lock when the pool is empty, and forces unlock when full. This produces an approximately balanced mix without invalid unlocks, reentrant acquisitions, skipped steps, or contention between threads. Ownership stays on the same thread. Initialization and final release of held locks happen outside measurement.

The measured duration surrounds only the API call. Pool selection and constant-time array swaps are outside the latency sample; they still contribute a small amount to the work needed to sustain throughput. Names, proxies, and arrays are created before the timed loop. Failed calls abort the test and are not recorded as successful samples.

In the **repo terminal**, use JDK 21 or newer to build the thin test JAR and install it into the local Simulator `user-lib`. Simulator's Maven artifacts must already be installed by its build:

```bash
mvn package
scripts/install-simulator-user-lib
```

The script uses `SIMULATOR_HOME`, or defaults to `../hazelcast-simulator`. The JAR contains only the custom benchmark classes; Hazelcast and Simulator libraries come from the Simulator runtime. No member-side JAR is required.

In the **Simulator terminal**, from the `simu-cp` root, distribute the updated Simulator installation to the load generators before running the test:

```bash
source ../hazelcast-simulator/.venv/bin/activate
cd k8s
inventory install simulator --hosts loadgenerators
perftest run single-operation-fencedlock.yaml
```

The scenario targets 500 API calls/s per load generator, or 1,000 calls/s across the two clients, with 40 threads per client. Roughly half are locks and half unlocks. The supplied scenario uses three CP groups and client response-thread bypass. The test class defaults to `cpGroupCount: 1` (the DEFAULT CP group); larger values distribute pre-created locks across that many named CP groups shared by both clients. Group selection happens before measurement. Use the separate `lock` and `unlock` report entries for latency comparisons. This benchmark measures uncontended locks; it does not replace the stock contended-lock scenario.

The optional member tuning profile selects ZGC and response-thread bypass. Apply it in the **repo terminal** before running the benchmark:

```bash
ansible-playbook k8s/deploy.yaml -e @k8s/vars/low-latency.yml
```

Reuse this override when redeploying that profile; deploying without it restores the normal member JVM and response-thread settings. To additionally increase the Raft snapshot threshold from 10,000 to 100,000 committed entries per CP group, use `-e @k8s/vars/snapshot-tuning.yml` instead. This profile includes the same JVM and response-thread settings. See [FencedLock tuning results](docs/fencedlock-tuning.md) for the measured comparisons and limitations. The short workload sweep is available as `k8s/fencedlock-tuning.yaml`. See the [CPU comparison](docs/fencedlock-cpu-comparison.md) for matching runs with a hard 3-vCPU member limit and the original CPU allocation.

### Cleanup

This command deletes the benchmark cluster, its persisted CP data, client VMs, subnet and VPC. It operates only on the configured benchmark resource names. Keep the deployment settings unchanged until cleanup completes, including the client count.

```bash
# In the repo terminal, from the repository root
ansible-playbook k8s/undeploy.yaml -e confirm_destroy=true
```

### Local validation

Run these checks in the **repo terminal** from the repository root:

```bash
python -m unittest discover -s checks -v
ansible-playbook k8s/deploy.yaml --syntax-check
ansible-playbook k8s/undeploy.yaml --syntax-check
```

The tests render templates and verify topology, internal endpoints, inventory, scenario settings, and cleanup scope without calling GCP. To also validate the pinned Operator chart, set `SIMU_CP_OPERATOR_CHART` to a local copy of `hazelcast-platform-operator-5.20.0.tgz` before running them. Cloud provisioning, CP initialization, and real benchmark execution still require a deployment.

## AWS EC2

Hazelcast members and Simulator load generators run on EC2 instances. Use `inventory_plan.yaml` to configure the region, network, instance types, and host counts, and select a scenario from the root-level test YAML files.

### Prerequisites

Complete the [Simulator setup](#simulator-setup), install the AWS CLI, and activate Simulator's Python 3.11 environment in the **Simulator terminal**. Run the AWS commands from the `simu-cp` root. On macOS:

```bash
brew install awscli
source ../hazelcast-simulator/.venv/bin/activate
```

AWS provisioning and benchmark commands use Simulator's own dependencies; the GKE controller environment is not needed for this workflow.

Configure AWS authentication for your account. For SSO, follow the [AWS CLI SSO configuration instructions](https://docs.aws.amazon.com/cli/latest/userguide/sso-configure-profile-token.html) and use the `default` profile, which the Terraform configuration expects:

```bash
aws configure sso --profile default
aws sso login --profile default
```

For subsequent sessions, activate the Simulator virtual environment and run `aws sso login --profile default`.

### Deploy and run

Review `inventory_plan.yaml` before provisioning. The supplied configuration targets `ap-south-1` and references a VPC, internet gateway, subnet CIDR, and AMI. Set these values for your account and region.

```bash
inventory apply
inventory install java
inventory install simulator
perftest run test-IAtomicLong.yaml
```

Alternatively, select another scenario, such as:

```bash
perftest run test-3member-iatomicreference-128kb-set-alter-cas-casopt.yaml
```

Review each scenario's Hazelcast version, license settings, host counts, and memory requirements before running it. To connect to a provisioned VM, use its address from the generated `inventory.yaml`:

```bash
ssh -i key ubuntu@<ip>
```

After changing Simulator test code, rebuild Simulator before running the scenarios:

```bash
(cd ../hazelcast-simulator && ./build)
```

### Cleanup

Delete the EC2 benchmark infrastructure from the repository root:

```bash
inventory destroy
```
