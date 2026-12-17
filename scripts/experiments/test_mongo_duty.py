import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from copy import deepcopy

from mongo_duty import HOSTS, SERVER, validate_case, validate_controls
from predicate import ROOT, read, sha256, write_json


class ReplicaSetTest(unittest.TestCase):
    def test_requires_election_abort_and_conflict_retry(self):
        control = dict(remaining=[], failover=dict(before=HOSTS[0], after=HOSTS[1], prior=0, recovered=3,
                                                   code=251, labels=["TransientTransactionError"]),
                       conflict=dict(initial=0, code=112, labels=["TransientTransactionError"], retryRead=2, final=3))
        validate_controls(control)
        for key, changes in (
                ("failover", [dict(after=HOSTS[0]), dict(prior=1), dict(recovered=0), dict(code=112)]),
                ("conflict", [dict(retryRead=0), dict(final=2), dict(code=251), dict(labels=[])])):
            for change in changes + [dict(labels=["UnknownTransactionCommitResult"])]:
                mutated = deepcopy(control)
                mutated[key].update(change)
                with self.subTest(key=key, change=change), self.assertRaises(ValueError):
                    validate_controls(mutated)
        with self.assertRaises(ValueError):
            validate_controls(dict(control, remaining=["probe"]))

    def test_only_confirmed_overlapping_snapshots_reach_checkers(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root / "skew"
            folder.mkdir()
            plan = root / "skew.json"
            write_json(plan, read(ROOT / "benchmarks/doctor-duty/skew.json"))
            history = folder / "history.json"
            write_json(history, read(ROOT / "benchmarks/regression/duty-skew/history.json"))
            script = folder / "command.js"
            script.write_bytes(b"fixture")
            start = dict(primary=HOSTS[1], database_version=SERVER.split(":")[1], driver_version="fixture")
            end = dict(remaining=[], final_primary=HOSTS[1])
            trace = [dict(event=e, elapsed_ns=i) for i, e in enumerate(read(history)["events"])]
            trace[1]["snapshot_sessions"] = 1

            def save(overlap):
                trace[2]["snapshot_sessions"] = overlap
                write_json(folder / "trace.json", trace)
                (folder / "console.log").write_text("".join("DUTY: " + json.dumps(r) + "\n"
                                                           for r in [start, *trace, end]), encoding="utf-8")
                write_json(folder / "capture.json", dict(**start, **end, plan_sha256=sha256(plan),
                           history_sha256=sha256(history), command_sha256=sha256(script),
                           trace_sha256=sha256(folder / "trace.json")))

            save(2)
            validate_case(root, "skew", HOSTS[1])
            with self.assertRaises(ValueError):
                validate_case(root, "skew", HOSTS[0])
            save(1)
            with self.assertRaises(ValueError):
                validate_case(root, "skew", HOSTS[1])
            save(2)
            (folder / "incomplete").touch()
            with self.assertRaises(ValueError):
                validate_case(root, "skew", HOSTS[1])
