"""Create a reproducible SDK archive without the Loyalty tree."""
import gzip
import hashlib
import io
from pathlib import Path
import tarfile

from module_sdk import VERSION

here = Path(__file__).resolve().parent
out = here.parent / "build" / "distributions"
out.mkdir(exist_ok=True, parents=True)
name = "bank-module-sdk-" + VERSION
path = out / (name + ".tar.gz")
with path.open("wb") as stream, gzip.GzipFile(fileobj=stream, mode="wb", mtime=0) as compressed:
    with tarfile.open(fileobj=compressed, mode="w") as tar:
        for item in ["module_sdk.py", "merchant.wat", "test_sdk.py", "README.md", "requirements.txt"]:
            data = (here / item).read_bytes()
            info = tarfile.TarInfo(name + "/" + item)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
print(hashlib.sha256(path.read_bytes()).hexdigest(), path.name)
