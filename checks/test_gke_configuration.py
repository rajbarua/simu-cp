"""Offline checks; no cloud credentials or network calls are used."""
import json
import os
from pathlib import Path
import shlex
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

import jinja2
import yaml

ROOT = Path(__file__).resolve().parents[1]
K8S = ROOT / 'k8s'


def load(path):
    return yaml.safe_load(path.read_text())


def render(role, name, **overrides):
    variables = load(K8S / 'vars/main.yml')
    variables.update(overrides)
    environment = jinja2.Environment(undefined=jinja2.StrictUndefined)
    environment.filters.update(quote=lambda value: shlex.quote(str(value)), to_json=json.dumps)
    template = environment.from_string((K8S / 'roles' / role / 'templates' / name).read_text())
    return template.render(variables)


class GkeConfigurationTest(unittest.TestCase):
    def test_local_secrets_and_generated_artifacts_are_ignored(self):
        paths = ['demo.license', 'credentials.json', 'service-account-dev.json',
                 '.env', '.env.local', 'private.pem', 'private.key', 'id_ed25519',
                 'id_rsa.pub', 'k8s/.kubeconfig', 'k8s/inventory.yaml',
                 'k8s/client-hazelcast.xml', 'k8s/.helm-values-backup.yaml',
                 'k8s/runs/example/report.html', 'target/example.jar']
        result = subprocess.run(['git', 'check-ignore', '--no-index', '--stdin'],
            input='\n'.join(paths) + '\n', cwd=ROOT, capture_output=True, text=True)
        self.assertEqual(set(paths), set(result.stdout.splitlines()), result.stderr)

    def test_license_tasks_do_not_log_secret_values(self):
        preflight = load(K8S / 'deploy.yaml')[0]['pre_tasks']
        read_license = next(t for t in preflight if t['name'] == 'Check license before provisioning resources')
        tasks = load(K8S / 'roles/hz/tasks/main.yml')
        create_secret = next(t for t in tasks if t['name'] == 'Create Hazelcast license secret')
        self.assertTrue(read_license['no_log'])
        self.assertTrue(create_secret['no_log'])

    def member(self, count=3):
        return yaml.safe_load(render('hz', 'hazelcast.yaml.j2', primary_cluster_size=count))

    def test_supported_cp_topologies_and_persistent_storage(self):
        for count in (3, 5, 7):
            with self.subTest(count=count):
                member = self.member(count)
                self.assertEqual('Hazelcast', member['kind'])
                self.assertEqual(count, member['spec']['clusterSize'])
                cp = member['spec']['cpSubsystem']
                self.assertEqual('50Gi', cp['pvc']['requestStorage'])
                self.assertEqual('premium-rwo', cp['pvc']['storageClassName'])
                self.assertEqual(['ReadWriteOnce'], cp['pvc']['accessModes'])
                self.assertEqual('kubernetes.io/hostname', member['spec']['scheduling']['affinity']['podAntiAffinity']['requiredDuringSchedulingIgnoredDuringExecution'][0]['topologyKey'])

    def test_low_latency_profile_preserves_quorum_storage_and_default_runtime(self):
        baseline = self.member()['spec']
        profile = load(K8S / 'vars/low-latency.yml')
        tuned = yaml.safe_load(render('hz', 'hazelcast.yaml.j2', **profile))['spec']
        self.assertEqual(['-Xms8g', '-Xmx8g'], baseline['jvm']['args'])
        self.assertEqual('2', baseline['properties']['hazelcast.operation.response.thread.count'])
        self.assertIn('-XX:+UseZGC', tuned['jvm']['args'])
        self.assertEqual('0', tuned['properties']['hazelcast.operation.response.thread.count'])
        for key in ('clusterSize', 'cpSubsystem', 'resources', 'scheduling'):
            self.assertEqual(baseline[key], tuned[key])

    def test_snapshot_profile_keeps_cp_persistence_and_topology_in_overrides(self):
        profile = load(K8S / 'vars/snapshot-tuning.yml')
        for count in (3, 5, 7):
            member = yaml.safe_load(render('hz', 'hazelcast.yaml.j2', primary_cluster_size=count, **profile))['spec']
            overrides = dict(arg[2:].split('=', 1) for arg in member['jvm']['args'] if arg.startswith('-Dhz.'))
            self.assertEqual(str(count), overrides['hz.cp-subsystem.cp-member-count'])
            self.assertEqual(str(count), overrides['hz.cp-subsystem.group-size'])
            self.assertEqual('true', overrides['hz.cp-subsystem.persistence-enabled'])
            self.assertEqual('/data/cp-data', overrides['hz.cp-subsystem.base-dir'])
            self.assertEqual('900', overrides['hz.cp-subsystem.data-load-timeout-seconds'])
            self.assertEqual('100000', overrides['hz.cp-subsystem.raft-algorithm.commit-index-advance-count-to-snapshot'])
            self.assertEqual(self.member(count)['spec']['cpSubsystem'], member['cpSubsystem'])
        self.assertFalse(any(arg.startswith('-Dhz.cp-subsystem.') for arg in self.member()['spec']['jvm']['args']))

    def test_members_remain_private_and_management_center_is_public_with_allowlist(self):
        member = self.member()['spec']
        self.assertNotIn('exposeExternally', member)
        self.assertNotIn('annotations', member)
        mc = yaml.safe_load(render('hz', 'management-center.yaml.j2'))
        self.assertEqual('ManagementCenter', mc['kind'])
        self.assertEqual('ClusterIP', mc['spec']['externalConnectivity']['serviceType'])
        selector = {'app.kubernetes.io/instance': 'hz-cp-mancenter'}
        service = yaml.safe_load(render('hz', 'management-center-service.yaml.j2',
            coordinator_cidr='203.0.113.1/32', management_center_service_selector=selector))
        self.assertEqual('LoadBalancer', service['spec']['type'])
        self.assertEqual(['203.0.113.1/32'], service['spec']['loadBalancerSourceRanges'])
        self.assertEqual(selector, service['spec']['selector'])
        self.assertEqual(8080, service['spec']['ports'][0]['targetPort'])
        self.assertNotIn('networking.gke.io/load-balancer-type', service['metadata'].get('annotations', {}))

    def test_deployment_and_teardown_manage_only_the_operator_helm_release(self):
        tasks = load(K8S / 'roles/hz/tasks/main.yml')
        charts = [t['kubernetes.core.helm']['chart_ref'] for t in tasks if 'kubernetes.core.helm' in t]
        self.assertEqual(['hazelcast/hazelcast-platform-operator'], charts)
        self.assertFalse(any(t.get('ansible.builtin.command', {}).get('argv', [None])[0] == 'helm' for t in tasks))
        secret = next(t['kubernetes.core.k8s']['definition'] for t in tasks if t['name'] == 'Create Hazelcast license secret')
        self.assertEqual({'license-key': '{{ hazelcast_license_key }}'}, secret['stringData'])
        blocks = [task for t in load(K8S / 'undeploy.yaml')[0]['tasks'] for task in t.get('block', [])]
        releases = [t['kubernetes.core.helm']['name'] for t in blocks if 'kubernetes.core.helm' in t]
        self.assertEqual(['{{ hazelcast_operator_release_name }}'], releases)
        mc = yaml.safe_load(render('hz', 'management-center.yaml.j2'))
        self.assertEqual({'enabled': True, 'size': '1Gi', 'storageClass': 'standard-rwo'}, mc['spec']['persistence'])

    def test_generated_client_addresses_and_leader_routing(self):
        for count in (3, 5, 7):
            with self.subTest(count=count):
                addresses = [f'172.16.0.{i + 10}' for i in range(count)]
                client = ET.fromstring(render('hz', 'client-hazelcast.xml.j2',
                    hazelcast_member_service_addresses={'results': [{'stdout': ip} for ip in addresses]}))
                ns = {'c': 'http://www.hazelcast.com/schema/client-config'}
                self.assertEqual(addresses, [a.text for a in client.findall('c:network/c:cluster-members/c:address', ns)])
                self.assertEqual('hz-cp', client.find('c:cluster-name', ns).text)
                self.assertEqual('ALL_MEMBERS', client.find('c:network/c:cluster-routing', ns).attrib['mode'])
                self.assertEqual('true', client.find('c:cp-direct-to-leader-routing', ns).text)

    def test_generated_inventory_works_for_simulator_and_ansible(self):
        vms = [{'networkInterfaces': [{'networkIP': '172.16.0.2', 'accessConfigs': [{'natIP': '203.0.113.2'}]}]},
               {'networkInterfaces': [{'networkIP': '172.16.0.3', 'accessConfigs': [{'natIP': '203.0.113.3'}]}]}]
        inventory = yaml.safe_load(render('gke', 'inventory.yaml.j2', client_vms={'results': vms},
            ssh_private_key_path='/tmp/key with spaces'))
        self.assertEqual({}, inventory['nodes']['hosts'])
        self.assertEqual(2, len(inventory['loadgenerators']['hosts']))
        host = inventory['loadgenerators']['hosts']['203.0.113.2']
        self.assertEqual('ubuntu', host['ssh_user'])
        self.assertEqual(host['ssh_user'], host['ansible_user'])
        self.assertEqual('/tmp/key with spaces', shlex.split(host['ssh_options'])[1])
        self.assertEqual('172.16.0.2', host['private_ip'])

    def test_scenarios_use_external_members_and_current_parameters(self):
        for path in (K8S / 'tests.yaml', K8S / 'sanity-tests.yaml'):
            for scenario in load(path):
                with self.subTest(scenario=scenario['name']):
                    self.assertEqual(0, scenario['node_count'])
                    self.assertEqual('maven=' + load(K8S / 'vars/main.yml')['hazelcast_version'], scenario['version'])
                    self.assertEqual('hazelcast-enterprise5', scenario['driver'])
                    for test in scenario['test']:
                        self.assertNotIn('keyValueSizeKb', test)
                        self.assertEqual(0, test.get('alterProb', 0))
                        probabilities = [v for k, v in test.items() if k.endswith('Prob')]
                        self.assertAlmostEqual(1, sum(probabilities))
                        if test['class'].endswith('FencedLockTest'):
                            self.assertEqual(1, test['threadCount'])
                        if test['class'].endswith('AtomicLongTest'):
                            self.assertFalse(scenario['verify_enabled'])

    def test_firewall_and_teardown_scope(self):
        tasks = load(K8S / 'roles/gke/tasks/main.yml')
        firewall = next(t['google.cloud.gcp_compute_firewall'] for t in tasks if 'google.cloud.gcp_compute_firewall' in t)
        self.assertNotIn('0.0.0.0/0', firewall['source_ranges'])
        self.assertIn('{{ coordinator_cidr }}', firewall['source_ranges'])
        self.assertEqual(['22', '9000-9001'], firewall['allowed'][0]['ports'])
        teardown = load(K8S / 'undeploy.yaml')[0]
        self.assertIn('confirm_destroy | default(false) | bool', teardown['tasks'][0]['ansible.builtin.assert']['that'])
        text = (K8S / 'undeploy.yaml').read_text()
        self.assertNotIn('--all', text)
        self.assertNotIn('failed_when: false', text)
        self.assertEqual('{{ kubeconfig_file }}', teardown['environment']['KUBECONFIG'])

    def test_subnet_teardown_supplies_required_module_arguments(self):
        teardown = load(K8S / 'undeploy.yaml')[0]['tasks']
        subnet = next(t['google.cloud.gcp_compute_subnetwork'] for t in teardown if 'google.cloud.gcp_compute_subnetwork' in t)
        creation = next(t['google.cloud.gcp_compute_subnetwork'] for t in load(K8S / 'roles/gke/tasks/main.yml') if 'google.cloud.gcp_compute_subnetwork' in t)
        self.assertEqual(creation['ip_cidr_range'], subnet['ip_cidr_range'])
        self.assertIn('{{ project_id }}/global/networks/{{ cluster_name }}-network', subnet['network']['selfLink'])
        self.assertEqual('absent', subnet['state'])

    def test_controller_runtime_is_isolated_from_simulator(self):
        for filename in ('deploy.yaml', 'undeploy.yaml'):
            play = load(K8S / filename)[0]
            self.assertEqual('{{ ansible_playbook_python }}', play['vars']['ansible_python_interpreter'])
        self.assertIn('collections_path = .venv/collections', (ROOT / 'ansible.cfg').read_text())
        self.assertNotIn('collections_path', (K8S / 'ansible.cfg').read_text())

    @unittest.skipUnless((ROOT / '.venv/bin/ansible-playbook').exists(), 'Install the GKE controller requirements')
    def test_controller_preflight_accepts_valid_settings_and_rejects_invalid_topology(self):
        deploy = load(K8S / 'deploy.yaml')[0]
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp) / 'fixture'
            fixture.write_text('offline-test-value')
            for count, version, snapshot, expected_success in ((3, '1.35.8-gke.1975000', None, True), (4, '1.35.8-gke.1975000', None, False), (3, '1.36.4', None, False), (3, '1.35.8-gke.1975000', 100000, True), (3, '1.35.8-gke.1975000', 0, False), (3, '1.35.8-gke.1975000', -1, False), (3, '1.35.8-gke.1975000', 2147483648, False)):
                with self.subTest(count=count, version=version, snapshot=snapshot):
                    play = {
                        'hosts': 'localhost', 'connection': 'local', 'gather_facts': False,
                        'vars_files': [str(K8S / 'vars/main.yml')],
                        'vars': dict(deploy['vars'], project_id='offline-test', coordinator_cidr='203.0.113.1/32',
                            primary_cluster_size=count, initial_node_count=count, gke_version=version,
                            credentials_file=str(fixture), ssh_pub_key_path=str(fixture),
                            ssh_private_key_path=str(fixture), hazelcast_license_file=str(fixture),
                            kubeconfig_file=str(Path(tmp) / 'cluster config'), hazelcast_namespace='offline-cp'),
                        'tasks': deploy['pre_tasks'] + deploy['post_tasks'],
                    }
                    if snapshot is not None:
                        play['vars']['cp_snapshot_commit_count'] = snapshot
                    playbook = Path(tmp) / 'preflight.yaml'
                    playbook.write_text(yaml.safe_dump([play]))
                    environment = dict(os.environ, HAZELCAST_LICENSE_KEY='', ANSIBLE_NOCOLOR='1',
                        ANSIBLE_REMOTE_TEMP=str(Path(tmp) / 'remote-tmp'))
                    environment.pop('ANSIBLE_CONFIG', None)
                    environment.pop('ANSIBLE_INVENTORY', None)
                    result = subprocess.run([str(ROOT / '.venv/bin/ansible-playbook'), str(playbook), '--extra-vars', json.dumps(play['vars'])],
                        env=environment, cwd=ROOT, capture_output=True, text=True)
                    self.assertEqual(expected_success, result.returncode == 0, result.stdout + result.stderr)
                    self.assertNotIn('Unable to parse', result.stderr)
                    self.assertNotIn('No inventory was parsed', result.stderr)
                    if expected_success:
                        self.assertIn("export KUBECONFIG=" + shlex.quote(str(Path(tmp) / 'cluster config')), result.stdout)
                        self.assertIn('kubectl config set-context --current --namespace=offline-cp', result.stdout)
                        self.assertIn('kubectl get pods', result.stdout)

    @unittest.skipUnless((ROOT / '.venv/bin/ansible-playbook').exists(), 'Install the GKE controller requirements')
    def test_operator_version_guard_rejects_unsupported_kubernetes(self):
        tasks = load(K8S / 'roles/hz/tasks/main.yml')
        guard = next(t for t in tasks if t['name'] == 'Require a Kubernetes version supported by the Operator')
        with tempfile.TemporaryDirectory() as tmp:
            for minor, success in (('35', True), ('36+', False)):
                with self.subTest(minor=minor):
                    version = {'serverVersion': {'major': '1', 'minor': minor, 'gitVersion': 'v1.' + minor}}
                    play = {'hosts': 'localhost', 'gather_facts': False,
                        'vars': {'kubernetes_version': {'stdout': json.dumps(version)}}, 'tasks': [guard]}
                    playbook = Path(tmp) / 'version-guard.yaml'
                    playbook.write_text(yaml.safe_dump([play]))
                    environment = dict(os.environ, ANSIBLE_CONFIG=str(ROOT / 'ansible.cfg'), ANSIBLE_NOCOLOR='1')
                    environment.pop('ANSIBLE_INVENTORY', None)
                    result = subprocess.run([str(ROOT / '.venv/bin/ansible-playbook'), str(playbook)],
                        cwd=ROOT, env=environment, capture_output=True, text=True)
                    self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
        self.assertTrue(load(K8S / 'vars/main.yml')['gke_version'].startswith('1.35.'))

    @unittest.skipUnless(os.environ.get('SIMU_CP_OPERATOR_CHART'), 'Set SIMU_CP_OPERATOR_CHART to the pinned Operator chart archive')
    def test_pinned_operator_chart_installs_cp_and_management_center_crds(self):
        result = subprocess.run(['helm', 'template', 'hazelcast-operator', os.environ['SIMU_CP_OPERATOR_CHART'],
            '--namespace', 'hazelcast-operator-system', '--set-json', 'watchedNamespaces=["simu-cp"]',
            '--set', 'phoneHomeEnabled=false'], check=True, capture_output=True, text=True)
        objects = [o for o in yaml.safe_load_all(result.stdout) if o]
        crds = {o['spec']['names']['kind']: o for o in objects if o['kind'] == 'CustomResourceDefinition'}
        self.assertIn('Hazelcast', crds)
        self.assertIn('ManagementCenter', crds)
        properties = crds['Hazelcast']['spec']['versions'][0]['schema']['openAPIV3Schema']['properties']['spec']['properties']
        self.assertIn('cpSubsystem', properties)
        self.assertTrue(any(o['kind'] == 'Deployment' for o in objects))


if __name__ == '__main__':
    unittest.main()
