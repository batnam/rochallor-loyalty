"""Check local RDS control-plane exports for one bank. Never contact AWS or a database."""
import argparse
import json
from pathlib import Path

DATABASES = ('loyalty_core', 'loyalty_earning', 'loyalty_redemption', 'loyalty_campaign', 'workflow')


def check_instance(name, instance, parameters):
    required = dict(DBName=name, DBInstanceStatus='available', Engine='postgres', MultiAZ=True,
                    StorageEncrypted=True, PubliclyAccessible=False, DeletionProtection=True)
    for key, expected in required.items():
        if instance.get(key) != expected:
            raise ValueError(f'{name} requires {key}={expected}')
    if not instance['EngineVersion'].startswith('16.') or instance['BackupRetentionPeriod'] < 7:
        raise ValueError(f'{name} requires PostgreSQL 16 and at least seven days of backups')
    if not instance.get('SecondaryAvailabilityZone') or instance['SecondaryAvailabilityZone'] == instance['AvailabilityZone']:
        raise ValueError(f'{name} needs a standby in another zone')
    group, = instance['DBParameterGroups']
    if group['ParameterApplyStatus'] != 'in-sync' or not any(
            p['ParameterName'] == 'rds.force_ssl' and p.get('ParameterValue') in ('1', 'on') for p in parameters):
        raise ValueError(f'{name} must have rds.force_ssl enabled and applied')
    if not instance['Endpoint']['Address'] or instance['Endpoint']['Port'] != 5432:
        raise ValueError(f'{name} requires a PostgreSQL endpoint on port 5432')


def verify(directory):
    endpoints = set()
    for name in DATABASES:
        instance, = json.loads((directory / f'{name}.json').read_text())['DBInstances']
        group, = instance['DBParameterGroups']
        params = directory / (group['DBParameterGroupName'] + '.parameters.json')
        check_instance(name, instance, json.loads(params.read_text())['Parameters'])
        endpoints.add(instance['Endpoint']['Address'])
    if len(endpoints) != len(DATABASES):
        raise ValueError('Each service and Engine needs a distinct writer')
    print('Five isolated Multi-AZ writer configurations verified from local exports')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    verify(parser.parse_args().directory)
