import unittest
from pathlib import Path
from module_sdk import build, inspect_package, classify, Invalid, seal

ROOT = Path(__file__).parent


class Contract(unittest.TestCase):
    def setUp(self):
        self.package = build(ROOT / "merchant.wat", "bank-b", "maker", 1)

    def test_examples(self):
        inspect_package(self.package)
        for mcc, group, reason in (("5411", "LOCAL", "PARTNER"), ("7011", "OTHER", "REGULAR")):
            for _ in range(2):
                result = classify(self.package, mcc)
                self.assertEqual((result["group"], result["reason"]), (group, reason))

    def test_contract(self):
        for field, bad in (("permissions", ["customer"]), ("input", "balance"), ("inputType", "NUMBER"),
                           ("unit", "USD"), ("sdk", "1.0"), ("kind", "ORDER"), ("fuel", 50000),
                           ("outputs", []), ("version", True), ("author", ""), ("bank", ""), ("id", "../x")):
            with self.subTest(field=field), self.assertRaises(Invalid):
                inspect_package(seal(dict(self.package["artifact"], **{field: bad})))
        for mcc in (None, "541", "1.00", 5411):
            with self.assertRaises(Invalid):
                classify(self.package, mcc)
        self.package["artifact"]["version"] = 2
        with self.assertRaises(Invalid):
            inspect_package(self.package)

    def test_untrusted_functions(self):
        import base64
        import wasmtime
        for definition in ('(import "host" "clock" (func))', '(import "bank" "order" (func))',
                           '(func (export "classify") (param i32) (result i32) i32.const 42)',
                           '(func (export "classify") (param i32) (result i32) (loop br 0) unreachable)',
                           '(func (export "classify") (param i32) (result f32) f32.const 0)',
                           '(memory 65535)'):
            binary = base64.b64encode(wasmtime.wat2wasm("(module " + definition + ")")).decode()
            with self.subTest(definition=definition), self.assertRaises(Invalid):
                inspect_package(seal(dict(self.package["artifact"], wasm=binary)))


if __name__ == "__main__":
    unittest.main()
