import unittest
from release import common_images, image_lock
from bank_profile import SERVICES


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        self.images = {"loyalty-" + name: "sha256:" + f"{i+1:064x}" for i, name in enumerate(SERVICES)}
        self.matrix = [{"bank": bank, "programs": count, "result": "passed", "images": dict(self.images),
                        "reconciliation": {"issues": []}} for bank, count in
                       [("bank-a", 1), ("bank-b", 3), ("bank-c", 2)]]

    def test_identical_images_with_complete_evidence(self):
        self.assertEqual(self.images, common_images(self.matrix))

    def test_reject_drift_incomplete_matrix_and_unexplained_items(self):
        with self.assertRaises(ValueError):
            common_images(self.matrix[:2])
        for name, value in (("images", {**self.images, "loyalty-core": "sha256:" + "b"*64}),
                            ("programs", 2), ("reconciliation", {"issues": ["missing credit"]})):
            with self.assertRaises(ValueError):
                common_images([self.matrix[0], {**self.matrix[1], name: value}, self.matrix[2]])

    def test_lock_requires_committed_matching_sources(self):
        lock = {"commit": "abc", "images": self.images}
        self.assertEqual(self.images, image_lock(lock, "abc"))
        for head in (None, "def"):
            with self.assertRaises(ValueError):
                image_lock(lock, head)
        with self.assertRaises(ValueError):
            image_lock({"commit": None, "images": self.images}, None)

    def test_require_distinct_successful_control_and_journey_runs(self):
        from release import check_pair

        shared = {"bank": "bank-a", "programs": 1, "adapterVersion": "sdk", "profileSha256": "one",
                  "reconciliation": {"orders": 1}}
        journey = {**shared, "suite": "journey", "runId": "j", "orders": 1, "points": [500, 800],
                   "currency": "VND", "payoutMinor": 5000,
                   "eligibility": {"priorDay": True, "deliveries": 2, "refund": "NO_POINTS", "balances": [0]}}
        controls = {**shared, "suite": "controls", "runId": "c", "approvalRecovered": True,
                    "settlement": {"bank": "bank-a", "settled": [
                        {"confirmation": "PAID", "bookedMinor": 5000, "currency": "VND", "debit": 100}]}}
        check_pair(journey, controls)
        for invalid in (controls, {**journey, "runId": "c"}, {**journey, "points": [500, 0]},
                        {**journey, "payoutMinor": 1}):
            with self.assertRaises(ValueError):
                check_pair(invalid, controls)

    def test_jar_difference_rejects_stale_sdk(self):
        import tarfile
        import tempfile
        from pathlib import Path
        from release import verify_adapter

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            jar = root / "java-reference-1.jar"
            jar.write_bytes(b"tested")
            sdk = root / "sdk.tar.gz"
            with tarfile.open(sdk, "w:gz") as tar:
                tar.add(jar, arcname="sdk/adapters/java-reference/build/install/java-reference/lib/" + jar.name)
            self.assertEqual(jar, verify_adapter(sdk, root))
            jar.write_bytes(b"changed")
            with self.assertRaises(ValueError):
                verify_adapter(sdk, root)
