import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from register_coverage import (FEATURES, abort_evidence, count_events, evaluate, generated_candidates,
                               opposing_writes, predict_features, propose, shared_predecessors, summarize)
from reduce import TextHistory


def row(plan, *features, scheduled=False):
    return dict(archive="archive", case=plan, trace=plan, plan=plan, scheduled=scheduled,
                events={key: int(key in features) for key in FEATURES})


class CoverageTest(unittest.TestCase):
    def test_sources_and_rereads_ignore_intervening_local_writes(self):
        history = TextHistory(b"w(1,0,0,0)\nr(1,0,1,1)\nr(1,0,1,1)\nw(1,1,1,1)\nr(1,1,1,1)\n"
                              b"r(1,1,1,2)\nr(1,2,1,2)\nw(1,2,2,3)\n")
        counts = count_events(history, [])
        self.assertEqual(2, counts["initial_read"])
        for key in ("own_write_read", "same_session_read", "other_session_read",
                    "stable_reread", "changed_reread", "multi_session_write"):
            self.assertEqual(1, counts[key])

    def test_shared_predecessors_group_exact_versions_before_first_write(self):
        history = TextHistory(
            b"w(1,0,0,0)\nw(2,0,0,0)\nw(1,5,1,1)\n"
            b"r(1,5,2,2)\nr(1,5,2,2)\nw(1,6,2,2)\nw(1,7,2,2)\n"
            b"r(1,0,3,3)\nr(1,5,3,3)\nw(1,8,3,3)\n"
            b"w(1,9,4,4)\nr(1,5,4,4)\nr(2,0,4,4)\nw(2,1,4,4)\n")
        group, = shared_predecessors(history)
        self.assertEqual(dict(key=1, value=5, source_txn=1, source_line=3, updates=[
            dict(session=2, txn=2, read_line=5, first_write_line=6),
            dict(session=3, txn=3, read_line=9, first_write_line=10)]), group)

    def test_shared_initial_version_requires_distinct_sessions(self):
        data = b"w(1,0,0,0)\nr(1,0,1,1)\nw(1,1,1,1)\nr(1,0,2,2)\nw(1,2,2,2)\n"
        group, = shared_predecessors(TextHistory(data))
        self.assertEqual(1, group["source_line"])
        self.assertEqual([], shared_predecessors(TextHistory(data.replace(b",2,2)", b",1,2)"))))

    def test_opposing_requests_are_scoped_to_live_attempts(self):
        trace = [
            dict(record_type="operation", txn_id=1, type="write", key=8, end_ns=1),
            dict(record_type="operation", txn_id=2, type="write", key=9, end_ns=2),
            dict(record_type="request", txn_id=1, type="write", key=9, op_id=2, start_ns=3),
            dict(record_type="request", txn_id=2, type="write", key=8, op_id=2, start_ns=4),
            dict(record_type="rollback", txn_id=1),
            dict(record_type="transaction", txn_id=1, status="aborted", attempt=0),
            dict(record_type="operation", txn_id=2, type="write", key=8, end_ns=5),
            dict(record_type="commit_request", txn_id=2),
            dict(record_type="rollback", txn_id=2),
            dict(record_type="transaction", txn_id=2, status="aborted", attempt=0),
        ]
        first, second = abort_evidence(trace)
        self.assertEqual({"line": 3, "stage": "write", "key": 9, "op_id": 2, "write_line": 1,
                          "opposing_request": {"txn_id": 2, "key": 8, "line": 4, "write_line": 2}},
                         first["outstanding"])
        self.assertEqual({"line": 8, "stage": "commit"}, second["outstanding"])
        for index, replacement in [(1, {"end_ns": 3}), (2, {"type": "read"}), (3, {"key": 7})]:
            altered = trace.copy()
            altered[index] = dict(altered[index], **replacement)
            self.assertNotIn("opposing_request", next(abort_evidence(altered))["outstanding"])
        repeated = trace[:3] + [dict(trace[1], end_ns=4)] + trace[3:]
        site = next(abort_evidence(repeated))["outstanding"]
        self.assertEqual(2, site["opposing_request"]["write_line"])
        sequential = trace[:3] + trace[4:6] + trace[3:4] + trace[8:]
        for row in abort_evidence(sequential):
            self.assertNotIn("opposing_request", row["outstanding"])

    def test_sql_states_are_from_the_failed_attempt(self):
        trace = [dict(record_type="transaction", txn_id=tid, attempt=i, status=status, sql_state=state)
                 for tid, i, status, state in [(1, 0, "aborted", "40001"), (2, 0, "aborted", None),
                                               (1, 1, "aborted", "40P01"), (1, 2, "committed", None)]]
        evidence = []
        counts = count_events(TextHistory(b"w(1,0,0,0)\nw(1,1,1,1)\n"), iter(trace), evidence=evidence)
        report = summarize([dict(row("a"), events=counts, aborts=evidence)])
        self.assertEqual({"retry": {"40001": 1, "40P01": 1}, "final_abort": {"unknown": 1}},
                         report["by_sql_state"])
        self.assertEqual([(1, 0), (1, 1), (2, 0)], [(a["txn_id"], a["attempt"]) for a in evidence])

    def test_retries_and_terminal_abort(self):
        trace = [dict(record_type="transaction", txn_id=tid, attempt=i, status=status)
                 for tid, i, status in [(1, 0, "aborted"), (1, 1, "aborted"), (1, 2, "committed"),
                                        (2, 0, "aborted")]]
        counts = count_events(TextHistory(b"w(1,0,0,0)\nr(1,0,1,1)\n"), trace)
        self.assertEqual(2, counts["retry"])
        self.assertEqual(1, counts["final_abort"])

    def test_different_executions_of_one_plan_can_cover_different_behaviours(self):
        result = summarize([row("a", "retry"), row("a", "changed_reread")])
        self.assertEqual(2, len(result["examples"]))
        self.assertEqual(1, result["hits"]["retry"])

    @patch("register_coverage.inspect", return_value=({"image_id": "fixed"}, {}, {}, {}))
    def test_probe_excludes_scheduled_and_already_tried_plans(self, _):
        results = {"rc": summarize([row("a")]), "rr": summarize([
            row("b", "retry", "final_abort", scheduled=True), row("a", "retry"), row("c", "stable_reread")])}
        config, selection = propose(results, "rc")
        self.assertEqual(["c"], [pick["plan"] for pick in selection["picks"]])
        self.assertEqual("unknown", config["cases"][0]["expected"])
        self.assertEqual({"probe-1": {"plan": "c"}}, config["input_sha256"])
        self.assertEqual("fixed", config["image"])
        results["rc"] = summarize([row("a"), row("c")])
        with self.assertRaisesRegex(ValueError, "No untried"):
            propose(results, "rc")

    def test_opposing_first_writes_require_two_sessions_and_two_shared_keys(self):
        def transaction(tid, *keys):
            return dict(id=tid, operations=[dict(type="WRITE", key=k) for k in keys])

        a = transaction(1, 4, 2, 1, 2)
        b = transaction(2, 1, 3, 2)
        first = dict(id=1, transactions=[a])
        other = dict(id=2, transactions=[b])
        self.assertEqual({"transactions": [1, 2], "keys": [2, 1]}, opposing_writes([first, other]))
        self.assertIsNone(opposing_writes([dict(id=1, transactions=[a, b])]))
        for txns in ([transaction(2, 2, 1, 2)], [transaction(2, 1), transaction(3, 2)]):
            self.assertIsNone(opposing_writes([first, dict(id=2, transactions=txns)]))

    @patch("register_coverage.inspect", return_value=({"image_id": "fixed"}, {}, {}, {}))
    def test_retry_selection_is_opt_in_and_stops_after_hit(self, _):
        with tempfile.TemporaryDirectory() as tmp:
            pool = Path(tmp)
            plan = pool / "point-1-history-1.json"
            doc = json.loads(Path("examples/plans/repeat-read.json").read_bytes())
            for session, keys in zip(doc["sessions"], [(1, 2), (2, 1)], strict=True):
                session["transactions"][0]["operations"] = [
                    dict(type="WRITE", key=k, value=session["id"]) for k in keys]
            plan.write_text(json.dumps(doc))
            entry = dict(file=plan.name, plan_sha256=hashlib.sha256(plan.read_bytes()).hexdigest(),
                         history_index=doc["historyIndex"], instance_id=doc["instanceId"],
                         seed=doc["parameters"]["seed"])
            (pool / "manifest.jsonl").write_text(json.dumps(entry))
            groups = {"rc": summarize([row("base", "multi_session_write")])}
            with self.assertRaisesRegex(ValueError, "No untried"):
                propose(groups, "rc", pool)
            _, selection = propose(groups, "rc", pool, probe_retry=True)
            self.assertEqual(["retry"], selection["picks"][0]["adds"])
            self.assertEqual([1, 2], selection["picks"][0]["opposing_writes"]["keys"])
            groups["rc"] = summarize([row("new", "multi_session_write", "retry")])
            with self.assertRaisesRegex(ValueError, "No untried"):
                propose(groups, "rc", pool, probe_retry=True)

    def test_prediction_respects_transaction_boundaries_and_competing_writers(self):
        read, write = dict(type="READ", key=1), dict(type="WRITE", key=1)
        first = dict(id=1, transactions=[dict(operations=[read, write, read]), dict(operations=[read])])
        self.assertEqual({"initial_read", "own_write_read", "same_session_read"}, predict_features([first]))
        second = dict(id=2, transactions=[dict(operations=[write])])
        self.assertEqual({"multi_session_write", "own_write_read"}, predict_features([first, second]))
        first["transactions"][0]["operations"].append(read)
        self.assertIn("stable_reread", predict_features([first, second]))

    @patch("register_coverage.inspect", return_value=({"image_id": "fixed"}, {}, {}, {}))
    def test_generated_pool_checks_identity_excludes_seen_and_stops_at_race_only_gaps(self, _):
        with tempfile.TemporaryDirectory() as tmp:
            pool = Path(tmp)
            plan = pool / "point-1-history-1.json"
            plan.write_bytes(Path("examples/plans/repeat-read.json").read_bytes())
            doc = json.loads(plan.read_bytes())
            digest = hashlib.sha256(plan.read_bytes()).hexdigest()
            entry = dict(file=plan.name, plan_sha256=digest, history_index=doc["historyIndex"],
                         instance_id=doc["instanceId"], seed=doc["parameters"]["seed"])
            manifest = pool / "manifest.jsonl"
            manifest.write_text(json.dumps(entry))
            config, selection = propose({"rr": summarize([row("old")])}, "rr", pool)
            self.assertEqual(plan.as_posix(), config["cases"][0]["plan"])
            self.assertEqual(["own_write_read"], selection["picks"][0]["adds"])
            self.assertEqual([], list(generated_candidates(pool, {digest})))
            with self.assertRaisesRegex(ValueError, "No untried"):
                propose({"rr": summarize([row("old", "own_write_read")])}, "rr", pool)
            for patch_fields, message in [({"seed": 999}, "matching"), ({"file": "../x"}, "filename"),
                                          ({"plan_sha256": "0" * 64}, "digest")]:
                manifest.write_text(json.dumps({**entry, **patch_fields}))
                with self.assertRaisesRegex(ValueError, message):
                    list(generated_candidates(pool, set()))

    def test_gain_requires_fresh_trace_and_matching_plan(self):
        results = {"rc": summarize([row("a")])}
        config = {"cases": [{"id": "probe-1"}]}
        pick = dict(plan="b", adds=["retry"])
        selection = dict(missing=["retry", "stable_reread"], picks=[pick])
        probe = dict(row("b", "stable_reread"), case="probe-1")
        with tempfile.TemporaryDirectory() as tmp, \
                patch("register_coverage.propose", return_value=(config, selection)), \
                patch("register_coverage.report", return_value={"rc": {"observations": [probe]}}):
            root = Path(tmp)
            (root / "experiment.yaml").write_text("cases: [{id: probe-1}]")
            result = evaluate(results, "rc", root)
            self.assertEqual(["stable_reread"], result["gained"])
            self.assertEqual(["retry"], result["remaining"])
            for plan, trace in [("c", "b"), ("b", "a")]:
                probe.update(plan=plan, trace=trace)
                with self.assertRaisesRegex(ValueError, "plan or reused"):
                    evaluate(results, "rc", root)
