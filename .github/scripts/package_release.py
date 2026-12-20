"""Assemble a loopback-only Compose distribution from the release workflow's tested artifacts."""
import re
import shutil
import subprocess
import sys
import tarfile
from pathlib import Path

import yaml

version = sys.argv[1]
if not re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", version):
    raise SystemExit("Expected a stable MAJOR.MINOR.PATCH version")

artifacts = Path("artifacts")
bundle = Path(f"rochallor-loyalty-{version}")
bundle.mkdir()
shutil.copy("LICENSE", bundle)
shutil.copy("docs/guides/release.md", bundle / "README.md")
(bundle / "docker").mkdir()
shutil.copy("src/docker/postgres-init.sql", bundle / "docker")
shutil.copytree("workflows", bundle / "workflows")
shutil.copy("deployment/rochallor-engine/publish.py", bundle / "docker")
compose = yaml.safe_load(Path("src/docker-compose.yml").read_text())
compose["name"] = "rochallor-loyalty-" + version.replace(".", "-")
compose["services"]["workflow-init"]["volumes"] = ["./workflows:/workflows:ro", "./docker/publish.py:/publish.py:ro"]
for name, service in compose["services"].items():
    if "ports" in service:
        service["ports"] = ["127.0.0.1:" + port for port in service["ports"]]
    if not name.startswith("loyalty-"):
        continue
    jar = artifacts / name / f"{name}-{version}.jar"
    shutil.copyfile(jar, bundle / jar.name)
    del service["build"]
    service.update(image="eclipse-temurin:25-jre", user="65534:65534",
                   volumes=[f"./{jar.name}:/app.jar:ro"],
                   entrypoint=["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app.jar"])

if len(list(bundle.glob("*.jar"))) != 7:
    raise SystemExit("Expected all seven services")
config = bundle / "compose.yaml"
config.write_text(yaml.safe_dump(compose, sort_keys=False))
subprocess.run(["docker", "compose", "-f", config, "config", "--quiet"], check=True)

release = Path("release")
release.mkdir()
for sdk in ("bank-integration-sdk", "bank-module-sdk"):
    archive, = (artifacts / sdk).rglob(f"{sdk}-*.tar.gz")
    shutil.copyfile(archive, release / archive.name)
with tarfile.open(release / f"{bundle.name}.tar.gz", "w:gz", compresslevel=1) as output:
    output.add(bundle)
