"""Isolated extension lab. Mount a pinned Linux Rochallor binary. Never contact a bank BPM."""
from pathlib import Path
import os
import secrets


def extend(overlay, env, offset):
    engine = Path(os.environ["LAB_ENGINE_BINARY"]).resolve(strict=True)
    services = overlay["services"]
    env["LAB_WORKFLOW_SERVICE"] = secrets.token_urlsafe(32)
    env["LAB_ROCHALLOR_KEY"] = secrets.token_urlsafe(32)
    env["LAB_BPM_KEY"] = secrets.token_urlsafe(32)
    env["LAB_WORKFLOW_FIXTURE"] = secrets.token_urlsafe(32)
    env["LAB_MODULE_SERVICE"] = secrets.token_urlsafe(32)
    db = "postgres://workflow:workflow@workflow-db:5432/workflow?sslmode=disable"
    overlay.setdefault("networks", {})["engine"] = {"internal": True}
    services["workflow-db"] = {
        "image": "postgres:16-alpine", "networks": ["engine"],
        "environment": {"POSTGRES_USER": "workflow", "POSTGRES_PASSWORD": "workflow"},
        "healthcheck": {"test": ["CMD", "pg_isready", "-U", "workflow"], "interval": "2s"}}
    services["rochallor"] = {
        "image": "python:3.12-slim", "networks": ["engine"], "user": "65534:65534",
        "depends_on": {"workflow-db": {"condition": "service_healthy"}},
        "volumes": [f"{engine}:/engine:ro"], "entrypoint": ["/engine"],
        "environment": {"WE_POSTGRES_DSN": db, "WE_DISPATCH_MODE": "polling"}}
    services["workflow-gateway"] = {
        "image": "python:3.12-slim", "networks": ["default", "engine"],
        "volumes": ["../simulators/workflow_gateway.py:/gateway.py:ro"],
        "command": ["python", "/gateway.py"],
        "ports": [f"127.0.0.1:{9305 + offset}:8080"],
        "environment": {"ROCHALLOR_KEY": "${LAB_ROCHALLOR_KEY}", "BPM_KEY": "${LAB_BPM_KEY}",
                        "FIXTURE_KEY": "${LAB_WORKFLOW_FIXTURE}"}}
    for name in ("loyalty-admin-bff", "loyalty-core"):
        services[name]["environment"]["BANK_WORKFLOW_KEY"] = "${LAB_WORKFLOW_SERVICE}"
    services["loyalty-core"]["environment"].update(
        BANK_WORKFLOW_ROCHALLOR_KEY="${LAB_ROCHALLOR_KEY}", BANK_WORKFLOW_BPM_KEY="${LAB_BPM_KEY}",
        BANK_WORKFLOW_ROCHALLOR="http://workflow-gateway:8080/rochallor",
        BANK_WORKFLOW_BPM="http://workflow-gateway:8080/bpm",
        BANK_WORKFLOW_ALLOW_COORDINATION="true", BANK_WORKFLOW_INTERVAL="PT0.2S", BANK_WORKFLOW_ALERT_SECONDS="4",
        EARNING_BASE_URL="http://core-proxy:8080")
    for name in ("loyalty-admin-bff", "loyalty-earning"):
        services[name]["environment"]["BANK_MODULES_KEY"] = "${LAB_MODULE_SERVICE}"
    env["LAB_MODULE_RUNNER"] = secrets.token_urlsafe(32)
    env["LAB_SCORE_KEY"] = secrets.token_urlsafe(32)
    module_runner(overlay)


def module_runner(overlay):
    overlay["networks"]["modules"] = {"internal": True}
    services = overlay["services"]
    services["module-runner"] = {
        "build": {"context": "..", "dockerfile": "deployment/module-runner/Dockerfile"},
        "networks": ["modules"], "read_only": True, "cap_drop": ["ALL"],
        "security_opt": ["no-new-privileges:true"], "mem_limit": "128m", "cpus": 0.5, "pids_limit": 32,
        "environment": {"RUNNER_KEY": "${LAB_MODULE_RUNNER}"}}
    services["loyalty-earning"]["networks"] = ["default", "modules"]
    services["loyalty-earning"]["environment"].update(
        BANK_POLICY_SOURCES_SCORES_PROGRAMS_0="1", BANK_POLICY_SOURCES_SCORES_FIELDS_SCORE="NUMBER",
        BANK_POLICY_SOURCES_SCORES_UNITS_SCORE="POINT", BANK_POLICY_SOURCES_SCORES_REQUIREREFERENCE="true",
        BANK_POLICY_SOURCES_SCORES_SERVICEKEY="${LAB_SCORE_KEY}",
        EARNING_RECOVERY_RETRY_SECONDS="5", EARNING_DELIVERY_POLL="PT1S",
        BANK_MODULES_RUNNER="http://module-runner:8080", BANK_MODULES_RUNNER_KEY="${LAB_MODULE_RUNNER}")
