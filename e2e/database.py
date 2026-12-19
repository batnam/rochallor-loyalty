"""PostgreSQL checks scoped to the disposable E2E Compose project."""
import json
import subprocess

import config


def psql(service, sql):
    command = config.compose_cmd("exec", "-T", "postgres", "psql", "-XqAt",
                                 "-v", "ON_ERROR_STOP=1", "-U", "loyalty", "-d", "loyalty_" + service)
    return subprocess.run(command, env=config.compose_env(), input=sql, text=True,
                          stdout=subprocess.PIPE, check=True, timeout=30).stdout.strip()


def snapshot(service, query):
    return json.loads(psql(service, f"""
        BEGIN READ ONLY;
        SELECT coalesce(json_agg(item), '[]') FROM ({query}) item;
        ROLLBACK;
    """))
