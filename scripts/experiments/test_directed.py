import itertools
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

import directed
from coverage_campaign import strategy
from reduce import TextHistory
from register_coverage import count_events
from read_changes import directed_pair
from run import ROOT, write_json


class DirectedTest(unittest.TestCase):
    def test_java_fixture_and_seeded_key_rotation(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "directed"
            files = directed.materialize(output, directed.BEHAVIOURS, 43)
            for key, fixture in (("plan", "directed.json"), ("schedule", "directed.schedule.json")):
                self.assertEqual((ROOT / "examples/plans" / fixture).read_bytes(), Path(files[key]).read_bytes())
            self.assertEqual(files, directed.materialize(output, reversed(directed.BEHAVIOURS), 43, True))
            with self.assertRaisesRegex(ValueError, "Changed directed"):
                directed.materialize(output, directed.BEHAVIOURS, 44, True)
            with self.assertRaises(FileExistsError):
                directed.materialize(output, directed.BEHAVIOURS, 43)

    def test_all_recipe_subsets_have_requested_read_sources_and_legal_waits(self):
        for size in range(1, len(directed.GOALS) + 1):
            for goals in itertools.combinations(directed.GOALS, size):
                plan, gates, reads = directed.synthesize(goals, -7)
                self.assertEqual((list(goals), reads, False), directed.decode(plan, gates))
                lines = [f"w({k},0,0,0)" for k in range(1, plan["parameters"]["keys"] + 1)]
                pending = {}
                for session in plan["sessions"]:
                    queue = []
                    for txn in session["transactions"]:
                        tid = txn["id"]
                        for i, step in enumerate(txn["operations"], 1):
                            queue.append((tid, i))
                            kind = step["type"][0].lower()
                            value = step.get("value", reads.get((tid, i)))
                            lines.append(f"{kind}({step['key']},{value},{session['id']},{tid})")
                        queue.append((tid, 0))
                    pending[session["id"]] = queue
                dependencies = {(g["before_txn"], g["before_op"]): (g["after_txn"], g["after_op"]) for g in gates}
                self.assertEqual(len(gates), len(dependencies))
                done = {None}
                while any(pending.values()):
                    start = len(done)
                    for queue in pending.values():
                        if queue and dependencies.get(queue[0]) in done:
                            done.add(queue.pop(0))
                    self.assertGreater(len(done), start, goals)
                counts = count_events(TextHistory(("\n".join(lines) + "\n").encode()), [])
                for goal in set(goals).intersection(directed.BEHAVIOURS):
                    self.assertGreater(counts[goal], 0, goals)
                if directed.ANOMALIES.intersection(goals):
                    control, serial_reads = directed.serial_control(plan)
                    self.assertNotEqual(serial_reads, reads)
                    self.assertEqual((list(goals), serial_reads, True), directed.decode(plan, control))

    def test_isolation_and_checker_spec_are_independent(self):
        self.assertEqual("accept", directed.expected(["write_skew"], directed.RR, "SNAPSHOT_ISOLATION"))
        self.assertEqual("reject", directed.expected(["write_skew"], directed.RR, "SERIALIZABLE"))
        for goal in ("changed_reread", "lost_update", "write_skew"):
            with self.assertRaises(ValueError):
                directed.expected([goal], directed.SER, "SERIALIZABLE")
        with self.assertRaises(ValueError):
            directed.synthesize(["final_abort"])
        self.assertEqual(("directed", ["same_session_read"]), strategy(
            ["changed_reread", "same_session_read", "retry"], directed.RR, True, True))
        self.assertEqual(("contention", []), strategy(["changed_reread", "retry"], directed.RR, True, True))

    def test_paired_comparison_rejects_wrong_role_and_environment(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            plan, gates, _ = directed.synthesize(["lost_update"])
            serial, _ = directed.serial_control(plan)
            cases = {}
            for name, schedule, verdict in (("directed", gates, "reject"), ("serial", serial, "accept")):
                folder = root / "plans" / name
                folder.mkdir(parents=True)
                write_json(folder / "plan.json", plan)
                write_json(folder / "schedule.json", schedule)
                cases[name] = dict(expected=verdict, plan_sha256="same", db_isolation=directed.RC,
                                   database_version="16", driver_version="42")
            checks = {(name, "PolySI", 1): ("parsed", case["expected"]) for name, case in cases.items()}
            verified = {}, {"checkers": ["PolySI"]}, cases, checks
            with patch("verify_delivery.inspect", return_value=verified), \
                    patch("read_changes.load_trace"), patch("read_changes.differences", return_value=[{}]):
                result = directed_pair(root)
                self.assertEqual({"serial": {"accept": 1}, "directed": {"reject": 1}}, result["verdicts"])
                with patch.dict(cases["serial"], driver_version="43"), self.assertRaisesRegex(ValueError, "driver"):
                    directed_pair(root)
                write_json(root / "plans/serial/schedule.json", gates)
                with self.assertRaisesRegex(ValueError, "control"):
                    directed_pair(root)

    def test_rejects_changed_gates_and_operations(self):
        plan, gates, _ = directed.synthesize(["lost_update"])
        with self.assertRaisesRegex(ValueError, "gates"):
            directed.decode(plan, gates[1:])
        plan["sessions"][0]["transactions"][0]["operations"][1]["value"] = 99
        with self.assertRaisesRegex(ValueError, "operations"):
            directed.decode(plan, gates)

    def test_trace_checks_reads_and_wait_timing(self):
        plan, gates, _ = directed.synthesize(["changed_reread"])
        events = []
        for tid, pos, kind, value in [(1, 1, "read", 0), (2, 1, "write", 1), (2, 2, "read", 1), (1, 2, "read", 1)]:
            start = 10 * (len(events) + 1)
            if (tid, pos) in ((1, 2), (2, 1)):
                events.append(dict(record_type="wait", txn_id=tid, op_id=pos, start_ns=0, end_ns=start - 1))
            events.append(dict(record_type="operation", txn_id=tid, op_id=pos, type=kind, key=1, value=value,
                               start_ns=start, end_ns=start + 1))
            if pos == 2:
                events.append(dict(record_type="transaction", txn_id=tid, status="committed", end_ns=start + 2))
        self.assertEqual([0, 1, 1], directed.verify_trace(plan, gates, events, directed.RC))
        events[-2]["value"] = 0
        with self.assertRaisesRegex(ValueError, "observation"):
            directed.verify_trace(plan, gates, events, directed.RC)
        events[1]["end_ns"] = 1
        with self.assertRaisesRegex(ValueError, "gate"):
            directed.verify_trace(plan, gates, events, directed.RC)
