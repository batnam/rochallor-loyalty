"""Restore four quiescent E2E databases to a disposable, network-isolated PostgreSQL container."""
import json
import secrets
import subprocess
import time
from datetime import datetime, timezone

import config
from database import snapshot
from reconcile import report

DATABASES = ("core", "earning", "redemption", "campaign")


def run(*args, **options):
    return subprocess.run(args, check=True, capture_output=True, timeout=180, **options).stdout


def compose(*args):
    return run(*config.compose_cmd(*args), env=config.compose_env())


def sql_reader(container):
    def read(service, query):
        statement = f"""BEGIN READ ONLY;
            SELECT coalesce(json_agg(item), '[]') FROM ({query}) item;
            ROLLBACK;"""
        output = run("docker", "exec", "-i", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                     "-U", "loyalty", "-d", "loyalty_" + service, input=statement.encode())
        return json.loads(output)
    return read


def inventory(read, service):
    tables = read(service, """
        SELECT tablename FROM pg_tables WHERE schemaname='public' AND tablename<>'shedlock' ORDER BY tablename
    """)
    selects = []
    for row in tables:
        name = row["tablename"]
        if not name.replace("_", "").isalnum():
            raise RuntimeError("unexpected table name")
        selects.append(f"""SELECT '{name}' AS name, count(*) AS rows,
            bit_xor(hashtextextended(to_jsonb(t)::text, 0)) AS checksum FROM "{name}" t""")
    if not selects:
        raise RuntimeError("no application tables found")
    return read(service, " UNION ALL ".join(selects) + " ORDER BY name")


def drill():
    if (config.compose_cmd()[3] != "rochallor-loyalty-e2e" or config.HOST not in ("localhost", "127.0.0.1")
            or config.PORT_OFFSET != 0):
        raise RuntimeError("run against the local E2E project after pausing traffic")
    source = compose("ps", "-q", "postgres").decode().strip()
    image = run("docker", "inspect", "--format", "{{.Image}}", source).decode().strip()
    baseline = report()
    if baseline["issues"]:
        raise RuntimeError("settle unexplained differences before backup")
    started = datetime.now(timezone.utc).isoformat()
    begin = time.monotonic()
    copies = {db: compose("exec", "-T", "postgres", "pg_dump", "-Fc", "-U", "loyalty", "loyalty_" + db)
              for db in DATABASES}
    backup = time.monotonic() - begin
    env = config.compose_env()
    env["POSTGRES_PASSWORD"] = secrets.token_urlsafe(36)
    restore = time.monotonic()
    isolated = run("docker", "run", "--rm", "-d", "--network", "none", "--tmpfs", "/var/lib/postgresql/data",
                   "-e", "POSTGRES_USER=loyalty", "-e", "POSTGRES_PASSWORD", image, env=env).decode().strip()
    try:
        for _ in range(60):
            # Require the post-init server, not the temporary Unix-socket-only initialization process.
            try:
                run("docker", "exec", isolated, "pg_isready", "-h", "127.0.0.1", "-U", "loyalty")
                break
            except subprocess.CalledProcessError:
                time.sleep(0.5)
        else:
            raise RuntimeError("restore server did not become ready")
        restored = sql_reader(isolated)
        result = {}
        for db, data in copies.items():
            name = "loyalty_" + db
            run("docker", "exec", isolated, "createdb", "-U", "loyalty", name)
            run("docker", "exec", "-i", isolated, "pg_restore", "--exit-on-error", "-U", "loyalty",
                "-d", name, input=data)
            target = inventory(restored, db)
            if target != inventory(snapshot, db):
                raise RuntimeError(f"{db} changed during backup or did not restore identically")
            result[db] = {"bytes": len(data), "tables": len(target), "rows": sum(t["rows"] for t in target)}
        after = report(snapshot=restored)
        if after != baseline:
            raise RuntimeError("restored data differs from the bank statement or original service projections")
        return {"started": started, "postgres": image, "backupSeconds": round(backup, 3),
                "restoreAndCheckSeconds": round(time.monotonic() - restore, 3), "databases": result,
                "reconciliation": after, "excluded": ["shedlock", "Kafka offsets", "service cutover"]}
    finally:
        run("docker", "rm", "-f", isolated)


if __name__ == "__main__":
    print(json.dumps(drill(), indent=2, sort_keys=True))
