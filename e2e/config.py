"""Shared constants + path/compose helpers for the loyalty E2E suite.

All of this is keyed off the live `docker compose` stack (base src/docker-compose.yml +
e2e/docker-compose.e2e.yml overlay). Service ports mirror the compose port mappings; the
host reaches Kafka on the EXTERNAL listener (localhost:29092).
"""
from __future__ import annotations

import os
from pathlib import Path

# --- repo layout -------------------------------------------------------------
E2E_DIR = Path(__file__).resolve().parent
REPO_ROOT = E2E_DIR.parent
SRC_DIR = REPO_ROOT / "src"
BASE_COMPOSE = SRC_DIR / "docker-compose.yml"
E2E_COMPOSE = E2E_DIR / "docker-compose.e2e.yml"
WIREMOCK_MAPPINGS = E2E_DIR / "wiremock" / "mappings"

# --- host endpoints (compose published ports) --------------------------------
HOST = os.environ.get("E2E_HOST", "localhost")
PORT_OFFSET = int(os.environ.get("E2E_PORT_OFFSET", 0))
CORE = f"http://{HOST}:{8081 + PORT_OFFSET}"
EARNING = f"http://{HOST}:{8082 + PORT_OFFSET}"
REDEMPTION = f"http://{HOST}:{8083 + PORT_OFFSET}"
CAMPAIGN = f"http://{HOST}:{8084 + PORT_OFFSET}"
BRIDGE = f"http://{HOST}:{8085 + PORT_OFFSET}"
MOBILE_BFF = f"http://{HOST}:{8090 + PORT_OFFSET}"
ADMIN_BFF = f"http://{HOST}:{8091 + PORT_OFFSET}"
CORE_PROXY = f"http://{HOST}:{9302 + PORT_OFFSET}"
PAYMENT_HUB = f"http://{HOST}:{9301 + PORT_OFFSET}"
WIREMOCK = f"http://{HOST}:{9300 + PORT_OFFSET}"

HEALTH_TARGETS = {
    name: url + "/actuator/health" for name, url in {
        "core-proxy": CORE_PROXY, "payment-hub": PAYMENT_HUB, "loyalty-core": CORE, "loyalty-earning": EARNING, "loyalty-redemption": REDEMPTION,
        "loyalty-campaign": CAMPAIGN, "loyalty-integration-bridge": BRIDGE,
        "loyalty-mobile-bff": MOBILE_BFF, "loyalty-admin-bff": ADMIN_BFF,
    }.items()
}
HEALTH_TARGETS["wiremock"] = WIREMOCK + "/__admin/mappings"

KAFKA_BOOTSTRAP = os.environ.get("E2E_KAFKA_BOOTSTRAP", f"{HOST}:{29092 + PORT_OFFSET}")

# --- canonical topics --------------------------------------------------------
TOPIC_INGRESS_CARD_SPEND = "loyalty.ingress.card_spend.v1"
TOPIC_EARN_TRANSLATED = "loyalty.earn.translated.v1"     # bridge -> earning
TOPIC_LEDGER = "loyalty.ledger.v1"                       # core outbox

# --- domain fixtures ---------------------------------------------------------
# A bank customer ID must never be used as the generated loyalty member ID.
PROGRAM_ID = 1
HUB_PROBE_CUSTOMER = 10**15  # Reserved for the independent Payment Hub contract test.
CUSTOMER_ID = 90001
TCS_VERSION = 1
CARD_SPEND_AMOUNT = 60_000          # one synthetic large spend, enough to cross SILVER
EXPECTED_EARN_POINTS = 60_000       # RATE perAmount=1 points=1 -> floor(amount) == amount
SILVER_THRESHOLD = 50_000           # core seed tier ladder

ADMIN_USER = "e2e-campaign-manager"
ADMIN_ROLE = "loyalty-campaign-manager"
CASA_ACCOUNT = "000-E2E-CASA"

# Voucher async path: the WireMock /provision stub returns this externalRef, the saga parks
# on it, and the test fires the resume webhook with jobHandle == this value.
VOUCHER_EXTERNAL_REF = "VPREF-E2E-1"
VOUCHER_WEBHOOK_HMAC_SECRET = "dev-only-local-secret"   # matches compose env

ASSUME_RUNNING = os.environ.get("E2E_ASSUME_RUNNING") == "1"
KEEP_STACK = os.environ.get("E2E_KEEP_STACK") == "1"


def compose_cmd(*args: str, project: str | None = None) -> list[str]:
    """`docker compose` invocation for the layered stack.

    --project-directory is the base file's dir (src/) so the base build contexts
    (./loyalty-core, ...) resolve; absolute -f paths make it cwd-independent.
    """
    return [
        "docker", "compose", "-p", project or os.environ.get("E2E_PROJECT", "rochallor-loyalty-e2e"),
        "--project-directory", str(SRC_DIR),
        "-f", str(BASE_COMPOSE),
        "-f", str(E2E_COMPOSE),
        *args,
    ]


def compose_env() -> dict[str, str]:
    env = dict(os.environ)
    env["E2E_WIREMOCK_MAPPINGS"] = str(WIREMOCK_MAPPINGS)
    return env
