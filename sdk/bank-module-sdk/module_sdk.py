"""Offline package builder and deterministic CARD_SPEND host. Never attach WASI or imports."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re

import wasmtime as wasm

VERSION = "0.1.0"
CONTRACT = dict(sdk=VERSION, kind="FUNCTION", input="mcc", inputType="TEXT", unit=None,
                permissions=["mcc"], outputType="TEXT", fuel=10000, source="CARD_SPEND")
CONFIG = wasm.Config()
CONFIG.consume_fuel = True
CONFIG.wasm_threads = False
CONFIG.wasm_relaxed_simd = False
CONFIG.cranelift_nan_canonicalization = True
CONFIG.parallel_compilation = False
ENGINE = wasm.Engine(CONFIG)


class Invalid(ValueError):
    pass


def require(condition, reason="INVALID_MANIFEST"):
    if not condition:
        raise Invalid(reason)


def seal(artifact):
    canonical = json.dumps(artifact, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()
    return {"artifact": artifact, "digest": hashlib.sha256(canonical).hexdigest()}


def build(path, bank, author, version):
    binary = wasm.wat2wasm(path.read_bytes())
    return seal(dict(CONTRACT, id=path.stem, bank=bank, version=version, author=author,
                     wasm=base64.b64encode(binary).decode(),
                     outputs=[dict(group="OTHER", reason="REGULAR"), dict(group="LOCAL", reason="PARTNER")],
                     tests={"5411": 1, "7011": 0}))


def manifest(package):
    require(isinstance(package, dict) and set(package) == {"artifact", "digest"})
    a = package["artifact"]
    require(isinstance(a, dict) and a.keys() == CONTRACT.keys() | {
        "id", "bank", "author", "version", "wasm", "outputs", "tests"})
    require(package == seal(a), "CONTENT_MISMATCH")
    require(all(type(a[k]) is type(v) and a[k] == v for k, v in CONTRACT.items()), "UNSUPPORTED_CONTRACT")
    for key in ("bank", "author", "id"):
        require(isinstance(a[key], str) and re.fullmatch("[a-zA-Z][a-zA-Z0-9_.@-]{0,63}", a[key]))
    require(type(a["version"]) is int and 0 < a["version"] <= 2147483647)
    require(isinstance(a["outputs"], list) and 2 <= len(a["outputs"]) <= 32)
    for item in a["outputs"]:
        require(isinstance(item, dict) and item.keys() == {"group", "reason"})
        require(all(isinstance(s, str) and re.fullmatch("[A-Z][A-Z_0-9]{0,31}", s) for s in item.values()))
    require(isinstance(a["tests"], dict) and 2 <= len(a["tests"]) <= 32)
    require(all(type(i) is int and 0 <= i < len(a["outputs"]) for i in a["tests"].values()))
    require(set(a["tests"].values()) == set(range(len(a["outputs"]))), "INCOMPLETE_TESTS")
    require(isinstance(a["wasm"], str) and len(a["wasm"]) <= 21848)
    try:
        raw = base64.b64decode(a["wasm"], validate=True)
        require(raw.startswith(b"\0asm") and len(raw) <= 16384)
        module = wasm.Module(ENGINE, raw)
    except (wasm.WasmtimeError, ValueError):
        raise Invalid("INVALID_WASM") from None
    require(not module.imports and len(module.exports) == 1, "CAPABILITY_DENIED")
    export = module.exports[0]
    require(export.name == "classify" and isinstance(export.type, wasm.FuncType)
            and export.type.params == export.type.results == [wasm.ValType.i32()], "INVALID_SIGNATURE")
    return module


def run(module, a, mcc):
    require(isinstance(mcc, str) and re.fullmatch("[0-9]{4}", mcc), "MISSING_MCC")
    with wasm.Store(ENGINE) as store:
        store.set_limits(memory_size=0, memories=0, tables=0, instances=1)
        store.set_fuel(a["fuel"])
        try:
            fn = wasm.Instance(store, module, []).exports(store)["classify"]
            code = fn(store, int(mcc))
        except (wasm.WasmtimeError, wasm.Trap):
            raise Invalid("EXECUTION_LIMIT_OR_TRAP") from None
        require(0 <= code < len(a["outputs"]), "INVALID_OUTPUT")
        return code, a["fuel"] - store.get_fuel()


def inspect_package(package):
    module = manifest(package)
    a = package["artifact"]
    for mcc, expected in a["tests"].items():
        for _ in range(2):
            code, _ = run(module, a, mcc)
            require(code == expected, "CONTRACT_TEST_FAILED")
    return dict(digest=package["digest"], tested=len(a["tests"]), sdk=VERSION)


def classify(package, mcc):
    code, cost = run(manifest(package), package["artifact"], mcc)
    return dict(package["artifact"]["outputs"][code], digest=package["digest"], fuel=cost)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="action", required=True)
    make = commands.add_parser("build")
    make.add_argument("source", type=Path)
    make.add_argument("bank")
    make.add_argument("author")
    make.add_argument("version", type=int)
    commands.add_parser("verify").add_argument("file", type=Path)
    args = parser.parse_args()
    try:
        if args.action == "build":
            package = build(args.source, args.bank, args.author, args.version)
            inspect_package(package)
            print(json.dumps(package))
        else:
            print(json.dumps(inspect_package(json.loads(args.file.read_text()))))
    except Invalid as error:
        parser.error(str(error))
