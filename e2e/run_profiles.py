"""Build the E2E images once and run the chosen lab profiles serially, resetting only the test project."""
import argparse
import secrets
from hashlib import sha256
from uuid import uuid4
from contextlib import ExitStack, suppress
import json
import re
import subprocess
import sys
import tempfile
import tarfile
from pathlib import Path

import config

sys.path.insert(0, str(config.REPO_ROOT))
from deployment.packaging.release import COUNTS, expanded_profile, image_lock as checked_images, revision, verify_adapter


def simulator_overlay(overlay, mode):
    # Confine the synthetic callback and batch providers to the disposable test deployment.
    env = overlay["services"]["loyalty-redemption"]["environment"]
    config_doc = json.loads(env["SPRING_APPLICATION_JSON"])
    config_doc["redemption"]["cashback"].update({"poll": "PT1S", "retry-delay": "PT2S", "max-checks": 15})
    env["SPRING_APPLICATION_JSON"] = json.dumps(config_doc, sort_keys=True, separators=(",", ":"))
    if mode == "sync":
        return
    overlay["services"]["bank-adapter"] = {
        "image": "python:3.12-slim",
        "environment": {"LAB_ADAPTER_MODE": mode},
        "command": ["python", "/payment_adapter.py"],
        "ports": ["127.0.0.1:9303:8080"],
        "volumes": ["../simulators/payment_adapter.py:/payment_adapter.py:ro", "adapter-data:/data"],
    }
    overlay["volumes"] = {"adapter-data": {}}
    env.update(PAYMENT_HUB_BASE_URL="http://bank-adapter:8080",
               REDEMPTION_CASHBACK_ACCOUNT_KEY="fixture-only-never-use-outside-simulator")


def isolate_ports(path, offset, adapter):
    # !override prevents Compose from also binding the base project's published ports.
    ports = {"loyalty-core": 8081, "loyalty-earning": 8082, "loyalty-redemption": 8083,
             "loyalty-campaign": 8084, "loyalty-integration-bridge": 8085, "loyalty-mobile-bff": 8090,
             "loyalty-admin-bff": 8091, "core-proxy": 9302, "payment-hub": 9301, "wiremock": 9300,
             "kafka": 29092}
    if adapter:
        ports["bank-adapter"] = 9303
    # Keep the six lab listeners below the Linux runner's ephemeral port range.
    kafka_host = 10092 + offset
    lines = ["services:", "  postgres:", "    ports: !override []"]
    for name, port in ports.items():
        target = 8080 if 9300 <= port <= 9303 else port
        host = kafka_host if name == "kafka" else port + offset
        lines.extend([f"  {name}:", f'    ports: !override ["127.0.0.1:{host}:{target}"]'])
        if name == "kafka":
            lines.extend(["    environment:",
                          f"      KAFKA_ADVERTISED_LISTENERS: INTERNAL://kafka:9092,EXTERNAL://localhost:{kafka_host}"])
    path.write_text("\n".join(lines) + "\n")
    return kafka_host


def program_overlay(overlay, root, count):
    if count == 1:
        return
    fixtures = root / "programs"
    fixtures.mkdir()
    (fixtures / "R__lab_programs.sql").write_text(f"""
        INSERT INTO program(program_id,program_code,qualifying_metric,expiry_months,current_tcs_version)
        SELECT n, 'LAB_REWARDS_'||n, 'ROLLING_12_MONTHS',24,1 FROM generate_series(2,{count}) n;
        INSERT INTO tier(program_id,tier_code,ordinal,qualifying_threshold,expiry_months_override)
        SELECT n,tier_code,ordinal,qualifying_threshold,expiry_months_override
          FROM tier CROSS JOIN generate_series(2,{count}) n WHERE program_id=1;
    """)
    core = overlay["services"]["loyalty-core"]
    core["volumes"] = [f"{fixtures}:/test-programs:ro"]
    core["environment"]["SPRING_FLYWAY_LOCATIONS"] = "classpath:db/migration,filesystem:/test-programs"
    overlay["services"]["loyalty-earning"]["environment"]["CORE_BASE_URL"] = "http://core-proxy:8080"


def controls_overlay(overlay, env, offset):
    env["LAB_IAM_FIXTURE"] = secrets.token_urlsafe(32)
    env["LAB_REVERIFICATION"] = secrets.token_urlsafe(32)
    overlay["services"]["loyalty-core"]["environment"]["BANK_IDENTITY_REVERIFICATION_KEY"] = "${LAB_REVERIFICATION}"
    env["LAB_IAM_SERVICE"] = secrets.token_urlsafe(32)
    overlay.setdefault("volumes", {})["iam-data"] = {}
    overlay["services"]["lab-iam"] = {
        "image": "python:3.12-slim",
        "volumes": ["../simulators/iam.py:/iam.py:ro", "iam-data:/data"],
        "command": ["python", "/iam.py"],
        "ports": [f"127.0.0.1:{9304 + offset}:8080"],
        "environment": {"LAB_ONLY": "1", "FIXTURE_KEY": "${LAB_IAM_FIXTURE}", "SERVICE_KEY": "${LAB_IAM_SERVICE}"}}
    for name in ("loyalty-core", "loyalty-admin-bff", "loyalty-mobile-bff", "loyalty-redemption"):
        settings = overlay["services"][name]["environment"]
        document = json.loads(settings["SPRING_APPLICATION_JSON"])
        document["bank"]["iam"] = {"base-url": "http://lab-iam:8080"}
        settings["SPRING_APPLICATION_JSON"] = json.dumps(document, sort_keys=True, separators=(",", ":"))
        settings["BANK_IAM_SERVICE_KEY"] = "${LAB_IAM_SERVICE}"
    overlay["services"]["loyalty-core"]["environment"]["REDEMPTION_BASE_URL"] = "http://core-proxy:8080"


def platform_images(images, project):
    return {i["ContainerName"].removeprefix(project + "-").removesuffix("-1"): i["ID"]
            for i in images if i["ContainerName"].startswith(project + "-loyalty-")}


def pin_images(services, reference, project, cleanup):
    if set(reference) != set(services):
        raise ValueError("image lock must cover the seven platform services")
    for name, image_id in reference.items():
        if not re.fullmatch("sha256:[0-9a-f]{64}", image_id):
            raise ValueError("invalid local image ID")
        image = f"{name}:{project}"
        subprocess.run(["docker", "image", "tag", image_id, image], check=True)
        cleanup.callback(subprocess.run, ["docker", "image", "rm", image], capture_output=True)
        services[name]["image"] = image


def run_matrix(banks, with_sdk=False, simulate=False, reports=None, multiple=False, controls=False, ops=False,
               image_lock=None, extensions=False):
    commit = revision()
    reference = checked_images(json.loads(image_lock.read_text()), commit) if image_lock else None
    sdk_hash = None
    if simulate or with_sdk:
        sdk, = (config.REPO_ROOT / "sdk/build/distributions").glob("bank-integration-sdk-*.tar.gz")
        sdk_hash = sha256(sdk.read_bytes()).hexdigest()
    for bank in banks:
        profile = config.REPO_ROOT / "docs/deployments" / bank / "profile.json"
        doc = json.loads(profile.read_text())
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as cleanup:
            if multiple:
                count = COUNTS[bank]
                if count > 1:
                    fixture = Path(tmp) / "lab.json"
                    fixture.write_bytes(expanded_profile(profile, bank))
                    profile = fixture
                    doc = json.loads(profile.read_text())
            compiled = subprocess.check_output([
                sys.executable, config.REPO_ROOT / "deployment/profiles/bank_profile.py", profile, "--bank", bank, "--render"])
            override = Path(tmp) / "profile.json"
            overlay = json.loads(compiled)
            if multiple:
                program_overlay(overlay, Path(tmp), count)
            if simulate:
                simulator_overlay(overlay, doc["payout"]["mode"])
            expected_services = {k: v for k, v in overlay["services"].items() if k.startswith("loyalty-")}
            relay = (with_sdk or simulate) and bank == "bank-a"
            if relay:
                libs = config.REPO_ROOT / "adapters/java-reference/build/install/java-reference/lib"
                if not libs.is_dir():
                    raise RuntimeError("build the SDK with python sdk/package.py first")
                verify_adapter(sdk, libs)
                overlay["services"]["bank-adapter"] = {
                    "image": "eclipse-temurin:25-jre",
                    "user": "65534:65534",
                    "volumes": [f"{libs}:/sdk:ro", f"{profile}:/profile.json:ro"],
                    "entrypoint": ["java", "-cp", "/sdk/*", "io.github.batnam.loyalty.adapter.ReferenceAdapter",
                                   "/profile.json", "http://payment-hub:8080", "8080", "--container"],
                }
                overlay["services"]["loyalty-redemption"]["environment"]["PAYMENT_HUB_BASE_URL"] = (
                    "http://bank-adapter:8080")
            project = f"loyalty-lab-{bank}-{uuid4().hex[:12]}"
            offset = {"bank-a": 10000, "bank-b": 15000, "bank-c": 20000}[bank]
            if controls:
                offset += 1000
            ports = Path(tmp) / "ports.yml"
            kafka_host = isolate_ports(ports, offset, simulate and not relay)
            env = config.compose_env()
            if controls:
                controls_overlay(overlay, env, offset)
            if extensions:
                from extension_lab import extend
                extend(overlay, env, offset)
                archive = config.REPO_ROOT / "sdk/build/distributions/bank-module-sdk-0.1.0.tar.gz"
                with tarfile.open(archive) as sdk_bundle:
                    sdk_bundle.extractall(tmp, filter="data")
                env["LAB_MODULE_SDK"] = str(Path(tmp) / "bank-module-sdk-0.1.0")
                subprocess.run([sys.executable, "-m", "unittest", "-v"], cwd=env["LAB_MODULE_SDK"], check=True)
                env.update(EXTENSION_EVIDENCE=str(Path(tmp) / "extensions.jsonl"),
                           E2E_SIMULATOR_OVERLAY=str(override))
            if reference is not None:
                pin_images(expected_services, reference, project, cleanup)
            override.write_text(json.dumps(overlay))
            env.update(E2E_HOST="127.0.0.1", E2E_KAFKA_BOOTSTRAP=f"127.0.0.1:{kafka_host}",
                       NO_PROXY="localhost,127.0.0.1", no_proxy="localhost,127.0.0.1")
            env.update(E2E_PROJECT=project, E2E_PORT_OFFSET=str(offset), E2E_PORTS_OVERLAY=str(ports))
            env.update(E2E_ASSUME_RUNNING="1", E2E_BANK_PROFILE=str(profile))
            if simulate:
                env["E2E_SIMULATOR_OVERLAY"] = str(override)
                env["E2E_SIMULATOR_REPORT"] = str(Path(tmp) / "journey.json")
            for ref in doc["secrets"].values():
                env[ref.removeprefix("env:")] = "synthetic-profile-test-only"

            def compose(*args, capture=False):
                return subprocess.run(config.compose_cmd("-f", str(override), "-f", str(ports), *args, project=project), check=True,
                                      cwd=config.REPO_ROOT, env=env, capture_output=capture, timeout=1800)

            try:
                if extensions and reference is not None:
                    compose("build", "module-runner")
                compose("up", "-d", "--build" if reference is None else "--no-build")
                images = json.loads(compose("images", "--format", "json", capture=True).stdout)
                actual = platform_images(images, project)
                if len(actual) != 7 or reference is not None and reference != actual:
                    raise RuntimeError("service images changed between banks")
                # Compare all seven effective, non-secret profile documents in the running containers.
                for name, service in expected_services.items():
                    expected = service["environment"]["SPRING_APPLICATION_JSON"]
                    current = compose("exec", "-T", name, "printenv", "SPRING_APPLICATION_JSON", capture=True)
                    if current.stdout.decode().strip() != expected:
                        raise RuntimeError(f"profile drift in {name}")
                reference = actual
                test = "control_cases.py" if controls else "simulator_cases.py" if simulate else "profile_cases.py"
                if ops:
                    test = "ops_cases.py"
                if extensions:
                    test = "extension_cases.py"
                command = [sys.executable, "-m", "pytest", test, "--tb=short"]
                if reports:
                    reports.mkdir(parents=True, exist_ok=True)
                    command += ["--junitxml", str(reports / f"{bank}.xml")]
                subprocess.run(command, cwd=config.E2E_DIR, env=env, check=True, timeout=600 if ops else 360)
                if revision() != commit or sdk_hash and sha256(sdk.read_bytes()).hexdigest() != sdk_hash:
                    raise RuntimeError("source or SDK changed during matrix")
                suite = "ops" if ops else "controls" if controls else "journey" if simulate else "profile"
                report = {"suite": suite, "bank": bank, "images": actual, "result": "passed", "commit": commit, "sdkSha256": sdk_hash,
                          "provider": "java-reference" if relay else "direct"}
                if extensions:
                    report.update(suite="extensions", programs=len(doc["programs"]),
                                  moduleSdkSha256=sha256(archive.read_bytes()).hexdigest(),
                                  engineImage=next(i["ID"] for i in images if i["ContainerName"] == project + "-rochallor-engine-1"),
                                  evidence=[json.loads(line) for line in Path(env["EXTENSION_EVIDENCE"]).read_text().splitlines()])
                if simulate:
                    report.update(json.loads(Path(env["E2E_SIMULATOR_REPORT"]).read_text()))
                    report["provider"] = doc["payout"]["mode"]
                    adapter = verify_adapter(sdk, libs) if relay else (
                        config.REPO_ROOT / "simulators/payment_adapter.py")
                    report["adapterVersion"] = "sha256:" + sha256(adapter.read_bytes()).hexdigest()
                    report["runId"] = project
                    report["programs"] = len(doc["programs"])
                    if not controls and not ops:
                        report["eligibility"] = json.loads((Path(tmp) / "eligibility.json").read_text())
                        if len(doc["programs"]) > 1:
                            report["split"] = json.loads((Path(tmp) / "split.json").read_text())
                    report["profileSha256"] = sha256(profile.read_bytes()).hexdigest()
                if reports:
                    (reports / f"{bank}.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
                print(json.dumps(report, sort_keys=True), flush=True)
            except (subprocess.SubprocessError, RuntimeError):
                with suppress(subprocess.SubprocessError):
                    compose("ps", "-a")
                    compose("logs", "--tail", "25", *json.loads(compiled)["services"])
                raise
            finally:
                compose("down", "-v", "--remove-orphans")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bank", action="append", choices=["bank-a", "bank-b", "bank-c"])
    parser.add_argument("--with-sdk", action="store_true", help="Route Bank A payout through the packaged SDK")
    parser.add_argument("--simulators", action="store_true", help="Test synthetic Kafka, callback and SFTP providers")
    parser.add_argument("--multiprogram", action="store_true", help="Exercise 1/3/2 lab programs with simulators")
    parser.add_argument("--ops-smoke", action="store_true", help="Run a short Bank B load and recovery drill")
    parser.add_argument("--controls", action="store_true", help="Exercise lab IAM, approvals and step-up")
    parser.add_argument("--image-lock", type=Path, help="Reuse the seven local image IDs from a report or manifest")
    parser.add_argument("--reports", type=lambda value: Path(value).resolve())
    parser.add_argument("--extensions", action="store_true", help="Isolated Policy Studio, module SDK and workflow lab")
    args = parser.parse_args()
    if args.extensions:
        if args.ops_smoke or args.with_sdk or args.simulators or args.multiprogram or args.controls:
            parser.error("--extensions runs independently")
        run_matrix(args.bank or ["bank-a", "bank-b", "bank-c"], reports=args.reports, multiple=True,
                   controls=True, image_lock=args.image_lock, extensions=True)
        sys.exit(0)
    if args.ops_smoke:
        if args.controls or args.bank and args.bank != ["bank-b"]:
            parser.error("--ops-smoke requires the isolated Bank B simulator")
        args.bank = ["bank-b"]
        args.multiprogram = True
    run_matrix(args.bank or ["bank-a", "bank-b", "bank-c"], args.with_sdk,
               args.simulators or args.multiprogram or args.controls, args.reports,
               args.multiprogram or args.controls, args.controls, args.ops_smoke, args.image_lock)
