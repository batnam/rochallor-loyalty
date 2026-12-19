"""Session fixtures: stack lifecycle (build/up/down), readiness polling, HTTP + Kafka clients.

The suite owns the stack by default: `pytest` runs `down -v` (clean slate) then `up -d --build`,
health-polls every service, yields, then `down -v` on teardown. Set E2E_ASSUME_RUNNING=1 to point
at an already-running stack (you are then responsible for a fresh DB — see config.CUSTOMER_ID),
and E2E_KEEP_STACK=1 to leave it up after the run.
"""
from __future__ import annotations

import json
import os
import subprocess
from pathlib import Path
import time

import pytest
import requests

import config
from bus import KafkaBus


def pytest_collection_modifyitems(items):
    # Run the original seeded journey before any isolated cases create extra catalogue entries.
    items.sort(key=lambda item: item.path.name != "test_full_flow.py")


def _compose(*args: str, timeout: int) -> None:
    subprocess.run(
        config.compose_cmd(*args),
        cwd=config.REPO_ROOT,  # Docker Buildx must also see the shared src/Dockerfile.
        env=config.compose_env(),
        check=True,
        timeout=timeout,
    )


def _wait_healthy(timeout_s: float = 240.0) -> None:
    deadline = time.time() + timeout_s
    pending = dict(config.HEALTH_TARGETS)
    last_err: dict[str, str] = {}
    while pending and time.time() < deadline:
        for name, url in list(pending.items()):
            try:
                response = requests.get(url, timeout=3)
                if response.status_code == 200 and (name == "wiremock" or response.json().get("status") == "UP"):
                    del pending[name]
                else:
                    last_err[name] = f"{response.status_code} {response.text[:100]}"
            except requests.RequestException as e:
                last_err[name] = repr(e)
        if pending:
            time.sleep(3)
    if pending:
        raise RuntimeError(
            "services not ready within "
            f"{timeout_s:.0f}s: { {n: last_err.get(n, 'unknown') for n in pending} }"
        )


@pytest.fixture(scope="session", autouse=True)
def stack():
    if config.ASSUME_RUNNING:
        _wait_healthy()
        yield
        return

    image_report = os.environ.get("E2E_IMAGE_REPORT")
    if image_report:
        from run_profiles import platform_images, revision

        commit = revision()
        if not commit:
            raise RuntimeError("image records require a clean lab checkout")
    # Use a dedicated E2E project so the developer stack and its data are never removed.
    _compose("down", "-v", "--remove-orphans", timeout=180)
    try:
        _compose("up", "-d", "--build", timeout=1800)
        _wait_healthy()
        if image_report:
            result = subprocess.check_output(config.compose_cmd("images", "--format", "json"),
                                             cwd=config.REPO_ROOT, env=config.compose_env())
            images = platform_images(json.loads(result), config.compose_cmd()[3])
            if len(images) != 7 or revision() != commit:
                raise RuntimeError("incomplete image record or modified lab sources")
            Path(image_report).parent.mkdir(parents=True, exist_ok=True)
            Path(image_report).write_text(json.dumps({"commit": commit, "images": images}, indent=2))
        yield
    finally:
        if not config.KEEP_STACK:
            _compose("down", "-v", "--remove-orphans", timeout=180)


@pytest.fixture(scope="session")
def http() -> requests.Session:
    s = requests.Session()
    s.headers.update({"Content-Type": "application/json"})
    return s


@pytest.fixture(scope="session")
def bus() -> KafkaBus:
    b = KafkaBus(config.KAFKA_BOOTSTRAP)
    yield b
    b.close()
