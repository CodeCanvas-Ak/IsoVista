import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from coverage_campaign import RC, campaign, experiment, strategy
from register_coverage import FEATURES, summarize
from run import write_json


def group(trace, *hits):
    row = dict(trace=trace, events={key: int(key in hits) for key in FEATURES},
               scheduled=False, plan="plan-" + trace, history=trace, case=trace,
               archive="test", database="16", driver="42", verdicts={})
    return {RC: summarize([row])}


class CampaignTest(unittest.TestCase):
    def test_isolation_and_retry_boundaries(self):
        rr = "TRANSACTION_REPEATABLE_READ"
        self.assertEqual(("repeat-read", ["changed_reread"]), strategy(["changed_reread"], RC, False))
        self.assertEqual(("repeat-read", ["stable_reread"]), strategy(["stable_reread"], rr, False))
        self.assertEqual(("serial-update", ["multi_session_write"]), strategy(["multi_session_write"], RC, False))
        self.assertEqual(("locality", []), strategy(["multi_session_write"], rr, False))
        self.assertEqual((None, []), strategy(["changed_reread", "retry"], rr, False))
        self.assertEqual(("contention", []), strategy(["retry"], RC, True))
        self.assertEqual((None, []), strategy(["final_abort"], RC, True))

    def test_replaces_old_pins_and_uses_control_verdict(self):
        pick = dict(plan="digest", candidate="p", schedule="s", schedule_sha256="order")
        for level, expected in ((RC, "reject"), ("TRANSACTION_REPEATABLE_READ", "accept")):
            result = experiment({"input_sha256": {"old": {}}}, "fixed", level, "repeat-read", pick)
            self.assertEqual({"repeat-read": {"plan": "digest", "schedule": "order"}}, result["input_sha256"])
            self.assertEqual(expected, result["cases"][0]["expected"])

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.base = self.root / "baseline"
        self.base.mkdir()
        self.output = self.root / "results"
        write_json(self.base / "manifest.json", {})
        for name in ("inspect", "report", "choose", "run"):
            mock = patch("coverage_campaign." + name)
            setattr(self, name, mock.start())
            self.addCleanup(mock.stop)
        self.inspect.return_value = ({"image_id": "fixed"}, {}, {}, {})
        self.base_group = group("base", *(set(FEATURES) - {"same_session_read", "retry", "final_abort"}))

        def execute(config, archive, resume):
            archive.mkdir()
            shutil.copyfile(config, archive / "experiment.yaml")
            write_json(archive / "manifest.json", {"image_id": "fixed"})
            return 0

        self.run.side_effect = execute
        self.choose.side_effect = lambda directory, mode, *args: dict(
            candidate="plan", plan="plan-" + mode, adds=["retry" if mode == "contention" else "same_session_read"])

    def test_custom_width_pinned_for_offline_audit(self):
        self.report.return_value = group("base", *FEATURES)
        with self.assertRaisesRegex(ValueError, "requires"):
            campaign(self.base, RC, self.output, 1, width=3)
        campaign(self.base, RC, self.output, 1, synthesize=True, width=3)
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            campaign(self.base, RC, self.output, 1, synthesize=True, width=4, audit=True)

    def test_feedback_uses_observations_and_audit_never_executes(self):
        samples = [self.base_group, group("locality", "same_session_read"), group("contention", "retry")]
        self.report.side_effect = samples * 3
        result = campaign(self.base, RC, self.output, 5, retry=True)
        self.assertEqual(["locality", "contention"], [s["mode"] for s in result["steps"]])
        self.assertEqual(["final_abort"], result["missing"])
        self.assertEqual("no_supported_gap", result["stop"])
        self.assertEqual(result, campaign(self.base, RC, self.output, 5, retry=True, audit=True))
        self.assertEqual(2, self.run.call_count)
        write_json(self.output / "round-1/observed.json", {})
        with self.assertRaisesRegex(ValueError, "evidence changed"):
            campaign(self.base, RC, self.output, 5, retry=True, audit=True)

    def test_missed_prediction_is_not_counted_and_budget_stops(self):
        self.report.side_effect = [self.base_group, group("locality", "retry")]
        result = campaign(self.base, RC, self.output, 1)
        self.assertEqual(["same_session_read"], result["steps"][0]["missed"])
        self.assertEqual(["retry"], result["steps"][0]["gained"])
        self.assertEqual("round_limit", result["stop"])
        self.assertEqual(1, self.run.call_count)

    def test_no_candidate_does_not_execute_and_extra_round_invalidates_audit(self):
        self.report.return_value = self.base_group
        self.choose.side_effect = None
        self.choose.return_value = None
        result = campaign(self.base, RC, self.output, 5)
        self.assertEqual("no_candidate", result["stop"])
        self.assertEqual([], result["steps"])
        (self.output / "round-2").mkdir()
        with self.assertRaisesRegex(ValueError, "Unexpected campaign round"):
            campaign(self.base, RC, self.output, 5, audit=True)
        self.run.assert_not_called()

    def test_failure_preserves_round_and_prevents_following_runs(self):
        self.report.return_value = self.base_group
        self.run.side_effect = None
        self.run.return_value = 1
        with self.assertRaisesRegex(ValueError, "Inconclusive"):
            campaign(self.base, RC, self.output, 4)
        self.assertTrue((self.output / "round-1/selection.json").exists())
        self.assertFalse((self.output / "coverage.json").exists())
        with self.assertRaises(FileExistsError):
            campaign(self.base, RC, self.output, 4)
        self.assertEqual(1, self.run.call_count)
