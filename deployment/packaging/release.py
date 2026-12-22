"""Lock a synthetic lab build to tested local image IDs. This does not authorize a bank pilot."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile

ROOT = Path(__file__).resolve().parents[2]
if not __package__:  # Direct invocation from the lab runbook or CI.
    sys.path.insert(0, str(ROOT))

from deployment.profiles.bank_profile import SERVICES, validate

COUNTS = {"bank-a": 1, "bank-b": 3, "bank-c": 2}


SOURCES = ("src", "sdk", "adapters", "simulators", "workflows", "deployment", "docs/deployments",
           "docs/openapi", "docs/asyncapi", "docs/dsl", "e2e")


def revision():
    if subprocess.check_output(["git", "status", "--porcelain", "--", *SOURCES], cwd=ROOT):
        return None
    return subprocess.check_output(["git", "rev-parse", "HEAD"], text=True, cwd=ROOT).strip()


def image_lock(lock, commit):
    if not commit or lock.get("commit") != commit:
        raise ValueError("image lock must match the current, committed lab sources")
    return lock["images"]


def expanded_profile(base, bank):
    profile = json.loads(base.read_text())
    for program in range(2, COUNTS[bank] + 1):
        profile["programs"].append({**profile["programs"][0], "id": program, "code": f"LAB_REWARDS_{program}"})
    validate(profile, bank)
    return base.read_bytes() if COUNTS[bank] == 1 else json.dumps(profile).encode()


def common_images(matrix):
    if len(matrix) != 3 or {row["bank"] for row in matrix} != set(COUNTS):
        raise ValueError("expected one report from each bank")
    reference = matrix[0]["images"]
    if set(reference) != {"loyalty-" + name for name in SERVICES} or not all(
            re.fullmatch("sha256:[0-9a-f]{64}", digest) for digest in reference.values()):
        raise ValueError("expected seven immutable image IDs")
    for row in matrix:
        if (row["programs"] != COUNTS[row["bank"]] or row["images"] != reference or row["result"] != "passed"
                or row["reconciliation"]["issues"] or row.get("split", {}).get("reconciliation", {}).get("issues")
                or row.get("settlement", {}).get("issues") or row.get("settlement", {}).get("waiting")):
            raise ValueError("deployment drift or unresolved report")
    return reference


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def verify_adapter(sdk, libs):
    """The Java container uses every JAR on the classpath, including transitive dependencies."""
    jars = {p.name: digest(p) for p in libs.glob("*.jar")}
    with tarfile.open(sdk, "r:gz") as archive:
        packed = {}
        for member in archive:
            if not member.isfile() or not member.name.endswith(".jar"):
                continue
            if "/adapters/java-reference/build/install/java-reference/lib/" not in member.name:
                continue
            name = Path(member.name).name
            if name in packed:
                raise ValueError("duplicate SDK dependency")
            with archive.extractfile(member) as content:
                packed[name] = hashlib.file_digest(content, "sha256").hexdigest()
    if not jars or jars != packed:
        raise ValueError("installed Java adapter differs from the SDK")
    adapter, = libs.glob("java-reference-*.jar")
    return adapter


def check_pair(run, auth):
    if (run.get("suite") != "journey" or auth.get("suite") != "controls"
            or not run.get("runId") or not auth.get("runId") or run["runId"] == auth["runId"]
            or run["bank"] != auth["bank"] or run["profileSha256"] != auth["profileSha256"]
            or run["adapterVersion"] != auth["adapterVersion"]):
        raise ValueError("expected independent journey and control reports for the same deployment")
    settlement = auth.get("settlement", {})
    settled = settlement.get("settled", [])
    if (auth.get("approvalRecovered") is not True or settlement.get("bank") != run["bank"]
            or len(settled) != 1 or settled[0].get("confirmation") != "PAID" or settled[0].get("debit") != 100
            or run.get("eligibility") != {"priorDay": True, "deliveries": 2, "refund": "NO_POINTS",
                                           "balances": [0] * min(2, run["programs"])}
            or run.get("orders") != 1 or run["reconciliation"].get("orders") != 1
            or auth["reconciliation"].get("orders") != 1 or run.get("points") != [500, 800]
            or (run.get("payoutMinor"), run.get("currency")) != (settled[0]["bookedMinor"], settled[0]["currency"])
            or run["programs"] > 1 and run.get("split", {}).get("balances") != [50, 20, 0][:run["programs"]]):
        raise ValueError("missing or inconsistent business evidence")


def bundle(directory, reports, controls, include_images):
    business, access = [[json.loads((root / f"{bank}.json").read_text()) for bank in COUNTS]
                        for root in [reports, controls]]
    images = common_images(business)
    if common_images(access) != images:
        raise ValueError("control runs used different images")
    for run, auth in zip(business, access):
        check_pair(run, auth)
    commit = revision()
    if not commit:
        raise ValueError("commit lab sources before packaging")
    sdk, = (ROOT / "sdk/build/distributions").glob("bank-integration-sdk-*.tar.gz")
    java = verify_adapter(sdk, ROOT / "adapters/java-reference/build/install/java-reference/lib")
    for run in business + access:
        if run.get("commit") != commit or run.get("sdkSha256") != digest(sdk):
            raise ValueError("rerun the matrix with the current commit and SDK")
        if run["bank"] == "bank-a":
            adapter = java
        else:
            adapter = ROOT / "simulators/payment_adapter.py"
        if run["adapterVersion"] != "sha256:" + digest(adapter):
            raise ValueError("the tested adapter has changed")
    directory.mkdir(parents=True, exist_ok=False)
    shutil.copy(sdk, directory)
    for run in business:
        bank = run["bank"]
        base = ROOT / "docs/deployments" / bank / "profile.json"
        file = directory / f"{bank}.profile.json"
        file.write_bytes(expanded_profile(base, bank))
        if digest(file) != run["profileSha256"]:
            raise ValueError("profiles differ from tested data")
        shutil.copy(reports / f"{bank}.json", directory / f"{bank}.journey.json")
        shutil.copy(controls / f"{bank}.json", directory / f"{bank}.control.json")
    scripts = sorted(ROOT.glob("src/loyalty-*/src/main/resources/db/**/*.sql"))
    contracts = [*ROOT.glob("docs/openapi/**/*.yaml"), *ROOT.glob("docs/asyncapi/**/*.yaml"),
                 *ROOT.glob("docs/dsl/**/*.json"), *ROOT.glob("workflows/**/*.json"),
                 *ROOT.glob("src/loyalty-integration-bridge/src/main/resources/schema/**/*.json"),
                 ROOT / "docs/deployments/profile.schema.json"]
    subprocess.run(["git", "archive", "--format=tar.gz", "-o", str(directory / "lab-sources.tar.gz"),
                    commit, "--", *SOURCES], check=True, cwd=ROOT)
    if include_images:
        subprocess.run(["docker", "image", "save", "--output", str(directory / "images.tar"), *images.values()],
                       check=True)
    lock = {"scope": "synthetic-lab", "commit": commit, "images": images,
            "migrationAndContractHashes": {str(p.relative_to(ROOT)): digest(p) for p in sorted(scripts + contracts)},
            "sha256": {p.name: digest(p) for p in sorted(directory.iterdir())}}
    (directory / "manifest.json").write_text(json.dumps(lock, sort_keys=True, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reports", required=True, type=Path)
    parser.add_argument("--controls", required=True, type=Path)
    parser.add_argument("--include-images", action="store_true")
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    bundle(args.destination.resolve(), args.reports, args.controls, args.include_images)
