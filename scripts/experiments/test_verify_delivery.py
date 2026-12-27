import copy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import yaml

from verify_delivery import compare, prepare


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        case = dict(expected="unknown", plan_sha256="plan", db_isolation="RC", evidence={}, sha256="a")
        self.key = ("free", "PolySI", 1)
        self.original = ({"image_id": "image"}, {}, {"free": case}, {self.key: ("parsed", "accept")})
        self.other = copy.deepcopy(self.original)

    def test_replay_requires_matching_bytes_parse_and_verdict(self):
        self.assertEqual([], compare(self.original, self.other, False))
        for result in (("different", "accept"), ("parsed", "reject")):
            self.other[3][self.key] = result
            with self.assertRaisesRegex(ValueError, "verdict"):
                compare(self.original, self.other, False)
        self.other[2]["free"]["sha256"] = "b"
        with self.assertRaisesRegex(ValueError, "input"):
            compare(self.original, self.other, False)

    def test_recapture_allows_new_interleaving_but_not_a_new_plan(self):
        case = self.other[2]["free"]
        case["sha256"] = "b"
        self.other[3][self.key] = ("new", "reject")
        self.assertEqual(["free"], compare(self.original, self.other, True))
        for change in (dict(plan_sha256="new"), dict(db_isolation="RR"),
                       dict(evidence={"plans/free/schedule.json": "new"})):
            candidate = copy.deepcopy(self.other)
            candidate[2]["free"].update(change)
            with self.assertRaisesRegex(ValueError, "plan"):
                compare(self.original, candidate, True)

    def test_recapture_rejects_changed_verdict_on_identical_bytes(self):
        self.other[3][self.key] = ("parsed", "reject")
        with self.assertRaisesRegex(ValueError, "verdict"):
            compare(self.original, self.other, True)

    def test_resource_and_schedule_mismatch(self):
        self.other[0]["budget"] = {"cpus": 8}
        with self.assertRaisesRegex(ValueError, "budget"):
            compare(self.original, self.other, False)
        self.other[0].pop("budget")
        self.other[3].clear()
        with self.assertRaisesRegex(ValueError, "schedule"):
            compare(self.original, self.other, True)

    def test_prepare_pins_image_and_frozen_files_without_overwriting(self):
        source = dict(id="free", expected="unknown", plan="old.json", schedule="old-schedule.json")
        self.original[1].update(schema_version=2, cases=[source], capture={}, image="mutable")
        self.original[2]["free"]["history"] = "inputs/free.txt"
        with tempfile.TemporaryDirectory() as tmp, patch("verify_delivery.inspect", return_value=self.original):
            root = Path(tmp).resolve()
            output = root / "configs"
            prepare(root, output)
            replay = yaml.safe_load((output / "replay.yaml").read_text(encoding="utf-8"))
            recapture = yaml.safe_load((output / "recapture.yaml").read_text(encoding="utf-8"))
            self.assertEqual("image", replay["image"])
            self.assertEqual("image", recapture["image"])
            self.assertEqual(1, replay["schema_version"])
            self.assertNotIn("capture", replay)
            self.assertTrue(replay["cases"][0]["history"].endswith("inputs/free.txt"))
            self.assertTrue(recapture["cases"][0]["plan"].endswith("plans/free/plan.json"))
            self.assertTrue(recapture["cases"][0]["schedule"].endswith("plans/free/schedule.json"))
            with self.assertRaises(FileExistsError):
                prepare(root, output)
