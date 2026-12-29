import json
import tempfile
import unittest
from pathlib import Path

import yaml

from protocol import CAPABILITIES, CATALOG, CHECKERS, register_capabilities, verify_checker
from analyze import sha256, verify_experiment
from run import ROOT, expand, load_config


class CheckerProtocolTest(unittest.TestCase):
    def test_viper_seed_is_optional_and_bound_to_archive(self):
        config = load_config(ROOT / "benchmarks/experiments/viper-tail.yaml")
        self.assertNotIn("viper_hash_seed", config)
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "experiment.yaml"
            for seed in (1, 4294967295):
                path.write_text(yaml.safe_dump(dict(config, viper_hash_seed=seed)), encoding="utf-8")
                loaded = load_config(path)
                cases, jobs = expand(loaded)
                manifest = dict(loaded, cases=cases, jobs=jobs, config_sha256=sha256(path))
                verify_experiment(path.parent, manifest)
                for changed in (None, True, 2):
                    with self.assertRaisesRegex(ValueError, "Viper hash seed"):
                        verify_experiment(path.parent, dict(manifest, viper_hash_seed=changed))

    def test_invalid_or_unused_viper_seed_fails_before_docker(self):
        config = load_config(ROOT / "benchmarks/experiments/viper-tail.yaml")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "experiment.yaml"
            for checker, seed in [("PolySI", 1)] + [("Viper", s) for s in
                                                    (None, True, "1", 1.5, -1, 0, 4294967296)]:
                with self.subTest(checker=checker, seed=seed):
                    path.write_text(yaml.safe_dump(dict(config, checkers=[checker], viper_hash_seed=seed)),
                                    encoding="utf-8")
                    with self.assertRaisesRegex(ValueError, "viper_hash_seed"):
                        load_config(path)

    def test_imported_ser_matrix_and_legacy_si_names(self):
        self.assertEqual({
            "PolySI": "SNAPSHOT_ISOLATION", "SMT_SI": "POLYSI+_SNAPSHOT_ISOLATION",
            "Viper": "VIPER_SNAPSHOT_ISOLATION", "SMT_SER": "SERIALIZABLE",
            "PolySER": "POLYSI_SERIALIZABLE",
        }, CHECKERS)
        self.assertEqual("none", CAPABILITIES["Viper"]["counterexample"])
        cases, jobs = expand(load_config(ROOT / "benchmarks/experiments/ser-comparison.yaml"))
        self.assertEqual(12, len(jobs))
        self.assertEqual(["accept", "reject"], [case["expected"] for case in cases])

    def test_captured_ser_matrix_and_write_skew_expectations(self):
        config = load_config(ROOT / "benchmarks/experiments/ser-captured.yaml")
        self.assertEqual(["PolySER", "SMT_SER"], config["checkers"])
        self.assertEqual(["accept", "reject", "reject", "unknown", "unknown"],
                         [case["expected"] for case in config["cases"]])
        # Write-skew is accepted under SI, so swapping checkers to PolySI must reject the SER expectation.
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "si-skew.yaml"
            path.write_text(yaml.safe_dump(dict(config, checkers=["PolySI"])), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Expected accept for skew-rr"):
                load_config(path)
            adjusted = dict(config, checkers=["PolySI"], cases=[
                dict(case, expected="accept") if case["id"] == "skew-rr" else case for case in config["cases"]
            ])
            path.write_text(yaml.safe_dump(adjusted), encoding="utf-8")
            self.assertEqual(["PolySI"], load_config(path)["checkers"])

    def test_incompatible_group_and_capture_fail_before_docker(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "invalid.yaml"
            for sample, names in (("ser-comparison", ["PolySI", "PolySER"]),
                                  ("ser-comparison", ["ELLE_TCC"]),
                                  ("si-captured", ["PolySI", "SMT_SER"]),
                                  ("ser-captured", ["PolySI", "PolySER"]),
                                  ("ser-captured", ["ELLE_TCC"])):
                source = ROOT / "benchmarks/experiments" / (sample + ".yaml")
                config = yaml.safe_load(source.read_text(encoding="utf-8"))
                config["checkers"] = names
                path.write_text(yaml.safe_dump(config), encoding="utf-8")
                with self.assertRaises(ValueError):
                    load_config(path)

    def test_conflicting_catalog_entries_and_wrong_resolution(self):
        entries = json.loads(CATALOG.read_text(encoding="utf-8"))
        with self.assertRaisesRegex(ValueError, "Duplicate isolation"):
            register_capabilities(entries + entries)
        check = dict(checker="PolySER", isolation="POLYSI_SERIALIZABLE",
                     resolved_isolation="SERIALIZABLE", history_sha256="abc")
        record = dict(status="completed", checker_results=[check], history_sha256="abc")
        job = dict(id="test", checker="PolySER")
        self.assertEqual(check, verify_checker(record, job))
        for key, value in (("isolation", "SERIALIZABLE"), ("checker", "SMT_SER"),
                           ("resolved_isolation", "SNAPSHOT_ISOLATION"), ("history_sha256", "xyz")):
            with self.assertRaises(ValueError):
                verify_checker(dict(record, checker_results=[{**check, key: value}]), job)
