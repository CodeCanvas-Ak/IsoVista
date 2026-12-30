import copy
import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import yaml

from analyze import load, sha256
from capture import freeze
from run import ROOT, archive_lock, load_config, write_json
from verify_delivery import compare, prepare, recover


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        case = dict(expected="unknown", plan_sha256="plan", db_isolation="RC", evidence={}, sha256="a")
        self.key = ("free", "PolySI", 1)
        self.original = ({"image_id": "image"}, {}, {"free": case}, {self.key: ("parsed", "accept")})
        self.other = copy.deepcopy(self.original)

    def test_recover_separates_verified_failed_and_interrupted_cases(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            archive, output = root / "archive", root / "output"
            (archive / "inputs").mkdir(parents=True)
            (archive / "runs").mkdir()
            config = load_config(ROOT / "benchmarks/experiments/si-captured.yaml")
            first = config["cases"][-1]
            config["cases"] = [dict(first, id=name) for name in ("ok", "failed", "started", "pending")]
            write_json(archive / "experiment.yaml", config)

            def collect(image, jar, plan, evidence, db, isolation):
                if plan.name == "failed":
                    raise ValueError("incomplete")
                if plan.name == "started":
                    raise KeyboardInterrupt
                (evidence / "history.txt").write_bytes(b"w(1,0,0,0)\nw(1,1,1,1)\n")
                (evidence / "trace.jsonl").write_bytes(b"{}\n")
                write_json(evidence / "capture.json", dict(status="complete", requested_isolation=isolation,
                           committed=1, plan_sha256=sha256(plan / "plan.json"),
                           history_sha256=sha256(evidence / "history.txt")))

            def inspect(source, plan, evidence):
                return dict(transactions=1, sha256=sha256(evidence / "history.txt"))

            with patch("capture.connection"), patch("capture.execute", side_effect=collect), \
                    patch("capture.inspect_capture", side_effect=inspect):
                with archive_lock(archive), self.assertRaises(KeyboardInterrupt):
                    freeze(config, ROOT, archive, "fixed-image", "jar", checkpoint=write_json)
                with archive_lock(archive), self.assertRaises(OSError):
                    recover(archive, output)
                # An empty evidence directory already marks an attempt, even before any files arrive.
                early = root / "early"
                with patch("sys.stderr", new_callable=io.StringIO):
                    recover(archive, early)
                self.assertEqual(["failed", "started"], load(early / "recovery.json")["possibly_executed"])
                # A collector may finish after the worker exits, without an atomic checkpoint.
                write_json(archive / "captures/started/capture.json", dict(status="complete"))
                with patch("sys.stderr", new_callable=io.StringIO) as warning:
                    recover(archive, output)
                self.assertIn("running or committed for: failed, started.", warning.getvalue())
                self.assertEqual(["failed", "started"], load(output / "recovery.json")["possibly_executed"])
                self.assertEqual({"ok": "verified", "failed": "failed", "started": "unsealed",
                                  "pending": "unsealed"}, load(output / "recovery.json")["cases"])
                replay = load_config(output / "replay.yaml")
                self.assertEqual("fixed-image", replay["image"])
                self.assertNotIn("capture", replay)
                self.assertEqual(["ok"], [c["id"] for c in replay["cases"]])
                remaining = load_config(output / "remaining.yaml")
                self.assertEqual(["failed", "started", "pending"], [c["id"] for c in remaining["cases"]])
                with self.assertRaises(FileExistsError):
                    recover(archive, output)
                with self.assertRaisesRegex(ValueError, "separate"):
                    recover(archive, archive / "nested")
                (archive / "inputs/ok.txt").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "history"):
                    recover(archive, root / "bad")
                (archive / "plans/pending/plan.json").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "plans"):
                    recover(archive, root / "bad")
                self.assertFalse((root / "bad").exists())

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
