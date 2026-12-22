"""Offline checks for the two optional stacks and the Kafka topic contract."""
import re
import unittest
from itertools import combinations
from pathlib import Path

import yaml

if __package__:
    from .preflight import check_instance
else:
    from preflight import check_instance

HERE = Path(__file__).resolve().parent
SRC = HERE.parents[1] / 'src'


def template(name):
    return yaml.safe_load((HERE / name).read_text())


class DataPlaneTest(unittest.TestCase):
    def test_private_subnets_in_separate_zones(self):
        for name in ('postgres.yaml', 'msk.yaml'):
            stack = template(name)
            subnets = [key for key, p in stack['Parameters'].items() if p['Type'] == 'AWS::EC2::Subnet::Id']
            checks = [a['Assert'] for rule in stack['Rules'].values() for a in rule['Assertions']]
            for pair in combinations(subnets, 2):
                zones = [{'Fn::ValueOf': [s, 'AvailabilityZone']} for s in pair]
                self.assertIn({'Fn::Not': [{'Fn::Contains': [[zones[0]], zones[1]]}]}, checks)

    def test_postgres_writer_for_each_database(self):
        stack = template('postgres.yaml')
        names = set(stack['Parameters']['Database']['AllowedValues'])
        self.assertEqual(names, {'workflow', 'loyalty_core', 'loyalty_earning', 'loyalty_campaign', 'loyalty_redemption'})
        for name in names - {'workflow'}:
            config = SRC / name.replace('_', '-') / 'src/main/resources/application.yml'
            self.assertIn('/' + name + '}', config.read_text())
        resources = stack['Resources']
        db = resources['Writer']
        self.assertEqual(db['Type'], 'AWS::RDS::DBInstance')
        for policy in ('DeletionPolicy', 'UpdateReplacePolicy'):
            self.assertEqual(db[policy], 'Retain')
        p = db['Properties']
        self.assertEqual(p['DBName'], {'Ref': 'Database'})
        for key in ('MultiAZ', 'StorageEncrypted', 'ManageMasterUserPassword', 'DeletionProtection'):
            self.assertIs(p[key], True)
        self.assertIs(p['PubliclyAccessible'], False)
        self.assertNotIn('MasterUserPassword', p)
        self.assertGreaterEqual(p['BackupRetentionPeriod'], 7)
        self.assertEqual(resources['PostgresParameters']['Properties']['Parameters']['rds.force_ssl'], '1')
        self.assertEqual(len(resources['PrivateSubnets']['Properties']['SubnetIds']), 2)
        self.assertIn('failover', resources['DatabaseEvents']['Properties']['EventCategories'])
        self.assertIn('sslmode=verify-full', str(stack['Outputs']['JdbcUrl']))

    def test_three_private_brokers_and_quorums(self):
        resources = template('msk.yaml')['Resources']
        cluster = resources['Cluster']['Properties']
        self.assertEqual(cluster['KafkaVersion'], '3.9.x.kraft')
        self.assertEqual(cluster['NumberOfBrokerNodes'], 3)
        nodes = cluster['BrokerNodeGroupInfo']
        self.assertEqual(len(nodes['ClientSubnets']), 3)
        self.assertEqual(nodes['ConnectivityInfo']['PublicAccess']['Type'], 'DISABLED')
        self.assertIs(cluster['ClientAuthentication']['Unauthenticated']['Enabled'], False)
        self.assertTrue(cluster['ClientAuthentication']['Tls']['CertificateAuthorityArnList'])
        self.assertEqual(cluster['EncryptionInfo']['EncryptionInTransit'], {'ClientBroker': 'TLS', 'InCluster': True})
        self.assertEqual(resources['WorkloadIngress']['Condition'], 'Serving')
        configuration = resources['Configuration']['Properties']
        self.assertNotIn('KafkaVersionsList', configuration)
        self.assertNotIn('AccessPhase', str(configuration['Name']))
        props, substitutions = configuration['ServerProperties']['Fn::Sub']
        self.assertEqual(substitutions['Unclaimed']['Fn::If'], ['Bootstrap', 'true', 'false'])
        settings = dict(line.split('=', 1) for line in props.splitlines())
        for key in ('default.replication.factor', 'offsets.topic.replication.factor', 'transaction.state.log.replication.factor'):
            self.assertEqual(settings[key], '3')
        for key in ('min.insync.replicas', 'transaction.state.log.min.isr'):
            self.assertEqual(settings[key], '2')
        for key in ('auto.create.topics.enable', 'unclean.leader.election.enable'):
            self.assertEqual(settings[key], 'false')
        self.assertLessEqual(int(settings['group.min.session.timeout.ms']), 6000)
        self.assertIn('OfflinePartitionsCount', str(resources))

    def test_all_channel_names_including_dynamic_dlq(self):
        pattern = re.compile(r'\bloyalty\.[a-z0-9_.]+\.v\d+(?:\.dlq)?')
        names = {'loyalty.ingress.v2.dlq'}
        for module in SRC.glob('loyalty-*'):
            for root in (module / 'src/main', module / 'infra/src/main'):
                for file in root.rglob('*'):
                    if file.suffix in {'.java', '.yml'}:
                        names.update(pattern.findall(file.read_text()))
        self.assertEqual(set(pattern.findall((HERE / 'Topics.java').read_text())), names)

    def test_rds_preflight_blocks_wrong_database_or_degraded_standby(self):
        instance = dict(DBName='workflow', DBInstanceStatus='available', Engine='postgres', EngineVersion='16.8',
                        MultiAZ=True, AvailabilityZone='region-a', SecondaryAvailabilityZone='region-b',
                        StorageEncrypted=True, PubliclyAccessible=False, BackupRetentionPeriod=14, DeletionProtection=True,
                        DBParameterGroups=[dict(DBParameterGroupName='ssl', ParameterApplyStatus='in-sync')],
                        Endpoint={'Address': 'test.example', 'Port': 5432})
        params = [{'ParameterName': 'rds.force_ssl', 'ParameterValue': '1'}]
        check_instance('workflow', instance, params)
        for changes in (dict(DBName='loyalty_core'), dict(MultiAZ=False), dict(SecondaryAvailabilityZone='region-a'),
                        dict(DBInstanceStatus='failing-over'), dict(PubliclyAccessible=True), dict(BackupRetentionPeriod=0)):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                check_instance('workflow', instance | changes, params)
        with self.assertRaises(ValueError):
            check_instance('workflow', instance, [])

    def test_tls_file_matches_app_settings(self):
        keys = set(line.split('=', 1)[0] for line in (HERE / 'client.properties.example').read_text().splitlines()
                   if '=' in line and not line.startswith('#'))
        self.assertEqual(keys, {'security.protocol', 'ssl.endpoint.identification.algorithm', 'ssl.key.password',
                                'ssl.truststore.location', 'ssl.truststore.type', 'ssl.truststore.password',
                                'ssl.keystore.location', 'ssl.keystore.type', 'ssl.keystore.password'})
        for role in ('core', 'campaign', 'redemption', 'earning', 'integration-bridge'):
            path, = (SRC / ('loyalty-' + role) / 'src/main/java').rglob('KafkaConfig.java')
            self.assertTrue(all(('"' + k + '"') in path.read_text() for k in keys))
