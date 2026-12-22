"""Validate one synthetic bank profile and emit a Compose override for the seven services."""
import argparse
import json
import sys
from pathlib import Path
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from jsonschema import Draft202012Validator, FormatChecker

SCHEMA = Path(__file__).resolve().parents[2] / "docs/deployments/profile.schema.json"
VALIDATOR = Draft202012Validator(json.loads(SCHEMA.read_text()), format_checker=FormatChecker())
SERVICES = ("core", "earning", "redemption", "campaign", "integration-bridge", "admin-bff", "mobile-bff")

# Changing partition count can move a customer's next event ahead of older records.
# Only create a fresh topic or accept an existing one with the intended partition count.
CAPACITY_TOPIC = """
/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --create --if-not-exists \
    --topic loyalty.earn.translated.v1 --partitions 12 --replication-factor 1
/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 --describe \
    --topic 'loyalty[.]earn[.]translated[.]v1' |
    awk '{ print } /PartitionCount:[[:space:]]+12[[:space:]]/ { ok=1 } END { exit !ok }' || {
        echo 'Expected 12 translated partitions. Check the broker or plan an offline migration.' >&2
        exit 1
    }
"""


def validate(doc, expected_bank):
    for error in VALIDATOR.iter_errors(doc):
        path = [str(item) for item in error.absolute_path]
        if error.validator == "additionalProperties":
            path.append(next(k for k in error.instance if k not in error.schema["properties"]))
        if error.validator == "required":
            path.append(next(k for k in error.validator_value if k not in error.instance))
        # Do not print untrusted input values, especially rejected secrets.
        raise ValueError(f"{'.'.join(path) or 'profile'} violates {error.validator}")
    if doc["bankId"] != expected_bank:
        raise ValueError("bankId does not match the requested deployment")
    try:
        ZoneInfo(doc["zone"])
    except (ZoneInfoNotFoundError, ValueError):
        raise ValueError("zone must be an IANA time zone") from None
    programs = doc["programs"]
    for name in ("id", "code"):
        if len({p[name] for p in programs}) != len(programs):
            raise ValueError(f"programs contains a duplicate {name}")
    for index, program in enumerate(programs):
        if program["currency"] not in doc["currencies"]:
            raise ValueError(f"programs.{index}.currency must be declared in currencies")
    payout = doc["payout"]
    if payout["enabled"]:
        if payout["mode"] != "sync":
            raise ValueError("payout.mode requires a certified adapter")
        if not payout["lookup"]:
            raise ValueError("payout.lookup is required for recovery")
        if not payout.get("endpoint"):
            raise ValueError("payout.endpoint is required")
        try:
            endpoint = urlsplit(payout["endpoint"])
            if endpoint.port == 0 or any(not part for part in endpoint.hostname.split(".")):
                raise ValueError()
        except ValueError:
            raise ValueError("payout.endpoint is invalid") from None
        if "cashbackKey" not in doc["secrets"]:
            raise ValueError("secrets.cashbackKey is required")


def compile_profile(doc, expected_bank, *, capacity=False):
    validate(doc, expected_bank)
    refs = {key: "${" + value.removeprefix("env:") + ":?missing lab secret}"
            for key, value in doc["secrets"].items()}
    program, ops, payout = doc["programs"][0], doc["operations"], doc["payout"]
    bank = {k: doc[k] for k in ("version", "zone", "identity", "currencies", "programs")}
    bank["id"] = doc["bankId"]
    bank["allowed-currencies"] = ",".join(sorted(doc["currencies"]))
    services = {}
    for service in SERVICES:
        config = {"bank": bank}
        env = {}
        if service == "core":
            # Each bank explicitly assigns approval routes. The base demo observes Program 1.
            env["BANK_WORKFLOW_OBSERVE_PROGRAM"] = "0"
        if service in ("earning", "campaign", "redemption"):
            config[service] = {"default-program-id": program["id"], "default-program-code": program["code"]}
        if service == "earning":
            config[service]["event-time-targets"] = True
            config[service]["session-timeout-ms"] = 6000 if capacity else 12000
            if capacity:
                config[service]["heartbeat-interval-ms"] = 1500
        if capacity and service in ("core", "earning"):
            config.setdefault(service, {})["outbox"] = {"relay-batch-size": 400}
        if service in ("mobile-bff", "admin-bff"):
            config[service] = {"security": doc["security"]}
        if service == "integration-bridge":
            config["bridge"] = {"channels": doc["channels"]}
            env["VOUCHER_WEBHOOK_HMAC_SECRET"] = refs["voucherKey"]
        if service in ("redemption", "campaign"):
            env["SPRING_FLYWAY_LOCATIONS"] = "classpath:db/migration,classpath:db/profile"
        if service == "campaign":
            env["SELECTION_HMAC_SECRET"] = refs["selectionKey"]
        if service == "redemption":
            config[service]["cashback"] = {"max-checks": ops["maxChecks"], "owner": ops["owner"],
                                          "retry-delay": f"PT{ops['delaySeconds']}S",
                                          "poll": f"PT{ops['pollSeconds']}S",
                                          "timeout-seconds": payout["timeoutSeconds"]}
            env["REDEMPTION_CASHBACK_ACCOUNT_KEY"] = refs["cashbackKey"] if payout["enabled"] else ""
            if payout["enabled"]:
                env["PAYMENT_HUB_BASE_URL"] = payout["endpoint"]
        env["SPRING_APPLICATION_JSON"] = json.dumps(config, sort_keys=True, separators=(",", ":"))
        services["loyalty-" + service] = {"environment": env}
    if capacity:
        services["translated-topic"] = {
            "image": "apache/kafka:3.9.0",
            "depends_on": {"kafka": {"condition": "service_healthy"}},
            "entrypoint": ["/bin/bash", "-eo", "pipefail", "-c", CAPACITY_TOPIC],
        }
        services["loyalty-earning"]["deploy"] = {"replicas": 4}
        for name in ("loyalty-earning", "loyalty-integration-bridge"):
            services[name]["depends_on"] = {"translated-topic": {"condition": "service_completed_successfully"}}
    return {"services": services}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("profile", type=Path)
    parser.add_argument("--bank", required=True, help="expected deployment ID")
    parser.add_argument("--render", action="store_true", help="print a Compose override to stdout")
    parser.add_argument("--capacity", action="store_true",
                        help="four Earning replicas in the lab, use with deployment/compose/capacity-ports.yml")
    args = parser.parse_args()
    try:
        doc = json.loads(args.profile.read_text())
        result = compile_profile(doc, args.bank, capacity=args.capacity)
    except (ValueError, OSError) as error:
        parser.error(str(error))
    if not doc["payout"]["enabled"]:
        print("Cashback disabled by payout.enabled in this lab profile.", file=sys.stderr)
    if args.render:
        if args.capacity:
            print("Add deployment/compose/capacity-ports.yml last to avoid binding port 8082 four times.", file=sys.stderr)
        print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
