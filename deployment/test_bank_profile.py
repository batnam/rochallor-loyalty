"""Lab profile compiler tests. Run from the repository root with unittest discovery."""
import json
import unittest
from copy import deepcopy
from pathlib import Path

from bank_profile import compile_profile

ROOT = Path(__file__).resolve().parents[1]


def profile(bank):
    return json.loads((ROOT / "docs/deployments" / bank / "profile.json").read_text())


class Profiles(unittest.TestCase):
    def test_samples_produce_seven_consistent_inputs(self):
        services = {p.name for p in (ROOT / "src").glob("loyalty-*") if p.is_dir()}
        for bank, currency in (("bank-a", "VND"), ("bank-b", "USD"), ("bank-c", "THB")):
            with self.subTest(bank=bank):
                inputs = compile_profile(profile(bank), bank)["services"]
                self.assertEqual(set(inputs), services)
                for service in inputs.values():
                    config = json.loads(service["environment"]["SPRING_APPLICATION_JSON"])
                    self.assertEqual(config["bank"]["id"], bank)
                    self.assertIn(currency, config["bank"]["currencies"])
                earning = inputs["loyalty-earning"]["environment"]["SPRING_APPLICATION_JSON"]
                self.assertEqual(json.loads(earning)["earning"]["session-timeout-ms"], 12000)
                payout = inputs["loyalty-redemption"]["environment"]
                if bank == "bank-a":
                    self.assertIn("${BANK_A_CASHBACK_KEY:?", payout["REDEMPTION_CASHBACK_ACCOUNT_KEY"])
                else:
                    self.assertEqual(payout["REDEMPTION_CASHBACK_ACCOUNT_KEY"], "")

    def test_rejects_invalid_settings_by_field(self):
        baseline = profile("bank-a")
        for path, invalid in [
                ("version", 2), ("environment", "prod"), ("zone", "Mars/Base"), ("bankId", "bank-b"),
                ("identity.source", ""), ("currencies.VND", 2), ("currencies.XXX", 3),
                ("programs.0.currency", "THB"), ("programs.0.id", 0),
                ("payout.lookup", False), ("payout.endpoint", "http://user:secret@bank-a"),
                ("payout.timeoutSeconds", 0), ("operations.maxChecks", 0),
                ("secrets.cashbackKey", "plain-text-key"), ("unexpected", True)]:
            with self.subTest(path=path):
                doc = deepcopy(baseline)
                node = doc
                *parents, name = path.split(".")
                for field in parents:
                    node = node[int(field)] if field.isdigit() else node[field]
                node[name] = invalid
                with self.assertRaises(ValueError) as caught:
                    compile_profile(doc, "bank-a")
                self.assertIn(path, str(caught.exception))
                self.assertNotIn("plain-text-key", str(caught.exception))

    def test_program_ids_and_codes_are_unique(self):
        for override in ({"code": "ALTERNATE"}, {"id": 2}):
            doc = profile("bank-a")
            doc["programs"].append({**doc["programs"][0], **override})
            with self.assertRaisesRegex(ValueError, "programs"):
                compile_profile(doc, "bank-a")

    def test_unsupported_payout_stays_disabled(self):
        for bank in ("bank-b", "bank-c"):
            doc = profile(bank)
            doc["payout"]["enabled"] = True
            with self.assertRaisesRegex(ValueError, "payout"):
                compile_profile(doc, bank)
