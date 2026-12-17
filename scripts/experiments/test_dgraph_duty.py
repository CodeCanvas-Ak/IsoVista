import json
import unittest
from copy import deepcopy

from dgraph_duty import ALPHAS, validate_outage, validate_trace
from predicate import ROOT, read
from dgraph_tx import ABORT_MESSAGE, Conflict, Tx


class DgraphDutyTest(unittest.TestCase):
    def test_overlap_requires_stable_transaction_and_confirmed_commits(self):
        events = read(ROOT / "benchmarks/regression/duty-skew/history.json")["events"]
        trace = [dict(event=e, start_ts=start, commit_ts=commit) for e, start, commit in
                 zip(events, [1, 2, 3, 2, 3, 2, 3, 6], [0, 0, 0, 0, 0, 4, 5, 0])]
        validate_trace("skew", trace)
        for index, field, value in [(3, "start_ts", 8), (4, "commit_ts", 4), (5, "commit_ts", 0),
                                    (5, "commit_ts", 3), (6, "commit_ts", 4)]:
            modified = deepcopy(trace)
            modified[index][field] = value
            with self.subTest(index=index, field=field), self.assertRaises(ValueError):
                validate_trace("skew", modified)

    def test_outage_requires_recovered_endpoint_and_surviving_majority(self):
        data = dict(leader="a1", stopped="a2", state="exited", uid="0x1", seed_commit=1, start=2, commit=3,
                    reads={a: 4 for a in ALPHAS}, removed=5, values={a: [dict(uid="0x1", value=77)] for a in ALPHAS})
        validate_outage(data)
        for changes in [dict(stopped="a1"), dict(state="running"), dict(commit=1),
                        dict(values={**data["values"], "a2": []})]:
            with self.assertRaises(ValueError):
                validate_outage(dict(data, **changes))

    def test_only_explicit_abort_is_retryable(self):
        mutation = dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=5, keys=["k"], preds=["p"])))
        for reply, retryable in [
            (dict(errors=[dict(message=ABORT_MESSAGE)]), True),
            (dict(errors=[dict(message="conflicting schema")]), False),
            (dict(data=dict(code="Success")), False),
            (dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=4, commit_ts=6))), False),
            (dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=5, commit_ts=5))), False),
        ]:
            calls = iter([mutation, reply])
            tx = Tx(lambda *args: next(calls))
            tx.mutate({"set": []})
            with self.assertRaises(RuntimeError) as error:
                tx.commit()
            self.assertEqual(isinstance(error.exception, Conflict), retryable)
            with self.assertRaises(RuntimeError):
                tx.abort()
            with self.assertRaises(RuntimeError):
                tx.commit()

    def test_accumulates_all_predicates_and_conflict_keys(self):
        requests = []

        def post(path, body, kind):
            requests.append((path, json.loads(body)))
            index = len(requests)
            context = dict(commit_ts=9) if index == 3 else dict(keys=["shared", str(index)], preds=[f"p{index}"])
            return dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=6, **context)))

        tx = Tx(post)
        tx.mutate({"set": []})
        tx.mutate({"set": []})
        self.assertEqual(tx.commit(), 9)
        self.assertEqual(requests[-1], ("/commit?startTs=6", dict(keys=["shared", "1", "2"], preds=["p1", "p2"])))
