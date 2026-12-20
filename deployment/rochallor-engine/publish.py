"""Publish immutable Loyalty definitions on the private Engine network."""
import json
import os
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def request(path, definition=None):
    url = os.getenv("ENGINE_URL", "http://rochallor-engine:8080") + "/v1/definitions" + path
    body = json.dumps(definition).encode() if definition is not None else None
    with urlopen(Request(url, data=body, headers={"Content-Type": "application/json"}), timeout=10) as res:
        return json.load(res)


def publish(source, version):
    definition = json.loads(source.read_text())
    name = definition["id"]
    path = f"/{name}/versions/{version}"
    try:
        current = request(path)
    except HTTPError as error:
        if error.code != 404:
            raise
        # Engine assigns monotonically increasing versions. Never overwrite a different definition.
        created = request("", definition)
        if created["version"] != version:
            raise ValueError(f"{name} expected v{version}, received v{created['version']}")
        current = request(path)
    if current != dict(definition, version=version):
        raise ValueError(f"{name} v{version} differs from {source}. Inspect the deployed definition.")
    print(f"Verified {name} v{version}")


def main(root):
    for directory in ("rule-activation", "voucher-redemption"):
        files = sorted((root / directory).glob("v*.json"), key=lambda p: int(p.stem[1:]))
        if not files:
            raise ValueError(f"Missing workflows in {directory}")
        for version, source in enumerate(files, 1):
            if source.name != f"v{version}.json":
                raise ValueError(f"Expected {directory}/v{version}.json")
            publish(source, version)


if __name__ == "__main__":
    main(Path("/workflows"))
