import unittest
from copy import deepcopy

import yaml

from analyze import load, observed_summary, sha256, size_summary
from observations import stages_by_size
from sweep import ROOT, counts, expand_sweep, verify_generated


class SweepTest(unittest.TestCase):
    def setUp(self):
        self.config = yaml.safe_load((ROOT / "benchmarks/experiments/si-sweep.yaml").read_text(encoding="utf-8"))

    def test_sampling_preserves_legacy_identity_and_separates_split(self):
        legacy = expand_sweep(self.config)
        self.config["sweep"]["sampling"] = ["legacy"]
        self.assertEqual(legacy, expand_sweep(self.config))
        self.config["sweep"]["sampling"].append("split")
        both = expand_sweep(self.config)
        self.assertEqual(2 * len(legacy), len(both))
        self.assertEqual(legacy.keys(), {k for k, p in both.items() if "sampling" not in p})
        del self.config["sweep"]["sampling"]
        params = self.config["benchmark"]["params"]
        params["sampling"] = "split"
        self.assertEqual(both.keys() - legacy.keys(), expand_sweep(self.config).keys())
        for invalid in (False, None, "typo"):
            params["sampling"] = invalid
            with self.assertRaisesRegex(ValueError, "sampling"):
                expand_sweep(self.config)

    def test_reject_ignored_sampling_even_with_matching_manifest_and_digest(self):
        path = ROOT / "examples/plans/two-sessions.json"
        record = dict(file=path.name, history_index=1, seed=42, plan_sha256=sha256(path),
                      instance_id=load(path)["instanceId"])
        point = dict(sessions=2, txns_per_session=1, ops_per_txn=3, read_ratio=0.5,
                     key_space=2, distribution="uniform", seed=42)
        verify_generated(point, path, record)
        for change in (dict(sampling="split"), dict(key_space=3), dict(ops_per_txn=4)):
            with self.assertRaisesRegex(ValueError, "Generated plan mismatch"):
                verify_generated(dict(point, **change), path, record)

    def test_full_matrix_and_independent_repetitions(self):
        points = expand_sweep(self.config)
        self.assertEqual(dict(plans=6, captures=12, checks=108, serial_check_budget_ms=25920000),
                         counts(self.config, points))
        self.config["sweep"] = {"seed": [43, 42], "txns_per_session": [8, 4, 2]}
        self.config["repeats"] = 1
        self.assertEqual(points, expand_sweep(self.config))
        self.assertEqual(36, counts(self.config, points)["checks"])

    def test_two_dimensions_and_invalid_combinations(self):
        self.config["sweep"] = {"read_ratio": [0, 0.5], "key_space": [4, 12]}
        points = expand_sweep(self.config)
        self.assertEqual({(0, 4), (0, 12), (0.5, 4), (0.5, 12)},
                         {(p["read_ratio"], p["key_space"]) for p in points.values()})
        for axes in ({}, {"seed": []}, {"key_space": [True]}, {"read_ratio": [0, -0.0]},
                     {"ops_per_txn": [2**30]}, {"distribution": ["other"]}, {"seed": [2**63]},
                     {"txns_per_session": [1, 1]}, {"read_ratio": [1.2]}, {"unsupported": [1]}):
            with self.subTest(axes=axes), self.assertRaises(ValueError):
                expand_sweep(dict(self.config, sweep=axes))

    def test_size_report_and_stages_separate_generators_and_isolation(self):
        rows = [dict(id=str(i), case=str(i), checker="PolySI", transactions=4, status="accept",
                     expected="unknown", limits_verified=True, generator=gen, db_isolation=level,
                     wall_ms=ms, checker_ms=ms, peak_cgroup_bytes=None, cpu_ms=None)
                for i, (gen, level, ms) in enumerate([("general/v1", "rc", 5), ("general/v2", "rc", 7),
                                                       ("general/v2", "rr", 11)])]
        summary = list(size_summary(observed_summary(rows)))
        self.assertEqual([5, 7, 11], [s["wall_ms_median"] for s in summary])
        stages = [dict(id=r["id"], stage="check", overlap=False, ms=r["wall_ms"]) for r in rows]
        result = stages_by_size(rows, stages)
        self.assertEqual([5, 7, 11], [r["ms"] for r in result])
        self.assertEqual(3, len({r["id"] for r in result}))

    def test_size_statistics_weight_independent_captures_equally(self):
        row = dict(checker="PolySI", verdict="accept", transactions=4,
                   peak_cgroup_bytes_median=None, checker_ms_median=1)
        observations = [dict(row, count=3, wall_ms_median=10), dict(row, count=1, wall_ms_median=50),
                        dict(row, count=2, wall_ms_median=20, verdict="reject")]
        accepted, rejected = size_summary(observations)
        self.assertEqual((2, 4, 30), (accepted["captures"], accepted["checks"], accepted["wall_ms_median"]))
        self.assertEqual(20, rejected["wall_ms_median"])
        self.assertIsNone(accepted["peak_cgroup_bytes_median"])

    def test_ser_sweep_matrix_and_isolation_support(self):
        ser = yaml.safe_load((ROOT / "benchmarks/experiments/ser-sweep.yaml").read_text(encoding="utf-8"))
        points = expand_sweep(ser)
        self.assertEqual(dict(plans=6, captures=12, checks=72, serial_check_budget_ms=17280000),
                         counts(ser, points))
        with self.assertRaises(ValueError):
            expand_sweep(dict(ser, checkers=["PolySI", "PolySER"]))

    def test_invalid_source_or_expectation(self):
        for change in ({"expected": "accept"}, {"cases": []}, {"checkers": ["PolySI", "PolySI"]}):
            with self.assertRaises(ValueError):
                expand_sweep(dict(self.config, **change))
        unsafe = deepcopy(self.config)
        unsafe["capture"]["password"] = "invalid"
        with self.assertRaises(ValueError):
            expand_sweep(unsafe)
