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
from protocol import CAPABILITIES
from verify_delivery import compare, prepare, recover, verify_group, verify_recovery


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
                intent = archive / "checkpoints/started.json"
                self.assertEqual({"id": "started", "state": "started"}, load(intent))
                (archive / "captures/started").rmdir()
                with patch("sys.stderr", new_callable=io.StringIO):
                    recover(archive, root / "intent-only")
                self.assertEqual(["failed", "started"], load(root / "intent-only/recovery.json")["possibly_executed"])
                # Older archives have no intent checkpoint.
                intent.unlink()
                (archive / "captures/started").mkdir()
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
                replay_root, db_root = root / "replayed", root / "recaptured"
                for folder, version in ((replay_root, 1), (db_root, 2)):
                    folder.mkdir()
                    write_json(folder / "manifest.json", dict(schema_version=version))
                with patch("verify_delivery.verify_group", return_value={}) as verify:
                    with self.assertRaisesRegex(ValueError, "Missing recovery results: remaining"):
                        verify_recovery(archive, [replay_root])
                    with self.assertRaisesRegex(ValueError, "duplicate"):
                        verify_recovery(archive, [db_root, db_root])
                    verify.reset_mock()
                    result = verify_recovery(archive, [db_root, replay_root])
                    self.assertEqual({"replay", "remaining"}, set(result))
                    self.assertEqual(remaining, verify.call_args_list[0].args[1])
                    self.assertEqual(replay, verify.call_args_list[1].args[1])
                with self.assertRaises(FileExistsError):
                    recover(archive, output)
                with self.assertRaisesRegex(ValueError, "separate"):
                    recover(archive, archive / "nested")
                (archive / "inputs/ok.txt").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "Changed delivery input: ok/history"):
                    load_config(output / "replay.yaml")
                with self.assertRaisesRegex(ValueError, "history"):
                    recover(archive, root / "bad")
                (archive / "plans/pending/plan.json").write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "Changed delivery input: pending/plan"):
                    load_config(output / "remaining.yaml")
                with self.assertRaisesRegex(ValueError, "plans"):
                    recover(archive, root / "bad")
                self.assertFalse((root / "bad").exists())

    def test_recovery_accepts_only_the_nonempty_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp)
            (archive / "runs").mkdir()
            config = load_config(ROOT / "benchmarks/experiments/si-captured.yaml")
            write_json(archive / "experiment.yaml", config)
            with archive_lock(archive), patch("capture.connection"), \
                    patch("capture.execute", side_effect=KeyboardInterrupt), self.assertRaises(KeyboardInterrupt):
                freeze(config, ROOT, archive, "image", "jar", checkpoint=write_json)
            result = archive / "result"
            result.mkdir()
            write_json(result / "manifest.json", {"schema_version": 2})
            with patch("verify_delivery.verify_group", return_value={}) as verify:
                self.assertEqual({"remaining": {}}, verify_recovery(archive, [result]))
                self.assertEqual(4, len(verify.call_args.args[1]["cases"]))

    def test_recovery_checks_original_inputs_and_cross_group_verdicts(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "inputs").mkdir()
            history = root / "inputs/free.txt"
            history.write_bytes(b"w(1,1,1,1)\n")
            digest = sha256(history)
            spec = dict(schema_version=1, checkers=["PolySI"], image="fixed", repeats=1,
                        cases=[dict(id="free", history="old/path.txt", expected="unknown")],
                        budget={"cpus": 1}, input_sha256={"free": {"history": digest}})
            manifest, config, cases, checks = self.original
            manifest.update(image_id="fixed", capabilities={"PolySI": CAPABILITIES["PolySI"]})
            config.update(copy.deepcopy(spec))
            config.pop("input_sha256")  # Legacy results still need to match the original bytes.
            cases["free"].update(sha256=digest, history="inputs/free.txt")
            with patch("verify_delivery.inspect", return_value=self.original):
                seen = {}
                self.assertEqual(dict(cases=["free"], checks=1, matched=0, unknown=1, accept=1, reject=0),
                                 verify_group(root, spec, seen))
                for other in (("parsed", "reject"), ("other", "accept")):
                    checks[self.key] = other
                    with self.assertRaisesRegex(ValueError, "Conflicting"):
                        verify_group(root, spec, seen)
                for field, value in (("budget", {}), ("repeats", 2), ("checkers", ["Viper"])):
                    with patch.dict(config, {field: value}), self.assertRaisesRegex(ValueError, field):
                        verify_group(root, spec, {})
                with patch.dict(manifest, image_id="other"), self.assertRaisesRegex(ValueError, "image"):
                    verify_group(root, spec, {})
                history.write_bytes(b"changed")
                with self.assertRaisesRegex(ValueError, "Changed delivery input"):
                    verify_group(root, spec, {})

    def test_changed_schedule_stops_the_whole_batch_before_capture(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = load_config(ROOT / "benchmarks/experiments/si-captured.yaml")
            cases = config["cases"][:2]
            config["cases"] = cases
            config["input_sha256"] = {
                case["id"]: {key: sha256(ROOT / case[key]) for key in ("plan", "schedule")}
                for case in cases}
            schedule = root / "schedule.json"
            schedule.write_bytes((ROOT / cases[-1]["schedule"]).read_bytes())
            cases[-1]["schedule"] = schedule.as_posix()
            path = root / "config.yaml"
            write_json(path, config)
            checked = load_config(path)
            schedule.write_bytes(schedule.read_bytes() + b" ")
            with self.assertRaisesRegex(ValueError, "Changed delivery input: repeat-rc/schedule"):
                load_config(path)
            with patch("capture.connection"), patch("capture.execute") as execute:
                with self.assertRaisesRegex(ValueError, "Changed delivery input: repeat-rc/schedule"):
                    freeze(checked, ROOT, root / "archive", "image", "jar", checkpoint=write_json)
                execute.assert_not_called()
            config["input_sha256"].pop("repeat-rc")
            write_json(path, config)
            with self.assertRaisesRegex(ValueError, "exactly"):
                load_config(path)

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
        self.original[2]["free"].update(history="inputs/free.txt", evidence={
            "plans/free/plan.json": "plan", "plans/free/schedule.json": "schedule"})
        with tempfile.TemporaryDirectory() as tmp, patch("verify_delivery.inspect", return_value=self.original):
            root = Path(tmp).resolve()
            output = root / "configs"
            prepare(root, output)
            replay = yaml.safe_load((output / "replay.yaml").read_text(encoding="utf-8"))
            recapture = yaml.safe_load((output / "recapture.yaml").read_text(encoding="utf-8"))
            self.assertEqual({"free": {"history": "a"}}, replay["input_sha256"])
            self.assertEqual({"free": {"plan": "plan", "schedule": "schedule"}}, recapture["input_sha256"])
            self.assertEqual("image", replay["image"])
            self.assertEqual("image", recapture["image"])
            self.assertEqual(1, replay["schema_version"])
            self.assertNotIn("capture", replay)
            self.assertTrue(replay["cases"][0]["history"].endswith("inputs/free.txt"))
            self.assertTrue(recapture["cases"][0]["plan"].endswith("plans/free/plan.json"))
            self.assertTrue(recapture["cases"][0]["schedule"].endswith("plans/free/schedule.json"))
            with self.assertRaises(FileExistsError):
                prepare(root, output)
