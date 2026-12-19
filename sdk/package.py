"""Assemble the local SDK release without source checkout, build caches, secrets or runtime state."""
import json
import subprocess
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SDK = ROOT / "sdk"


def package():
    wrapper = ROOT / "src/loyalty-integration-bridge/gradlew"
    subprocess.run([wrapper, "-p", SDK, "build", ":java-reference:installDist", "--max-workers=2"], check=True)
    jars = SDK / "bank-integration-sdk/build/libs"
    artifact, = [p for p in jars.glob("bank-integration-sdk-*.jar") if not p.name.endswith("-sources.jar")]
    release = artifact.stem
    output = SDK / "build/distributions" / (release + ".tar.gz")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(output, "w:gz") as archive:
        archive.add(SDK / "README.md", arcname=release + "/README.md")
        archive.add(artifact, arcname=f"{release}/lib/{artifact.name}")
        sources = artifact.with_name(artifact.stem + "-sources.jar")
        archive.add(sources, arcname=f"{release}/lib/{sources.name}")
        for pattern in (
            "sdk/contract-test-kit/conftest.py", "sdk/contract-test-kit/test_adapter.py",
            "sdk/contract-test-kit/test_transports.py", "sdk/contract-test-kit/requirements.txt",
            "sdk/contract-test-kit/contracts-1.0.json", "sdk/contract-test-kit/adapter-1.0.json", "adapters/ingress.py", "adapters/samples/*",
            "adapters/java-reference/build/install/java-reference", "adapters/java-reference/src/main/java",
            "docs/deployments/profile.schema.json", "docs/asyncapi/loyalty-ingress.yaml",
            "docs/openapi/loyalty-mobile-bff.yaml", "docs/openapi/internal/loyalty-core.yaml",
            "docs/openapi/internal/loyalty-redemption.yaml", "docs/openapi/bank-adapter.yaml",
        ):
            files = list(ROOT.glob(pattern))
            if not files:
                raise FileNotFoundError(pattern)
            for file in files:
                archive.add(file, arcname=f"{release}/{file.relative_to(ROOT)}")
        for bank in ("bank-a", "bank-b", "bank-c"):
            file = ROOT / "docs/deployments" / bank / "profile.json"
            profile = json.loads(file.read_text())
            if profile["environment"] != "lab" or not all(v.startswith("env:") for v in profile["secrets"].values()):
                raise ValueError("only lab secret references may be bundled")
            archive.add(file, arcname=f"{release}/{file.relative_to(ROOT)}")
        for schema in (ROOT / "src/loyalty-integration-bridge/src/main/resources/schema").glob("*.v1.json"):
            archive.add(schema, arcname=f"{release}/schemas/{schema.name}")
    print(output)


if __name__ == "__main__":
    package()
