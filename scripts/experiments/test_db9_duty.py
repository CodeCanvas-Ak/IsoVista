import json
import tempfile
import unittest
from pathlib import Path

from db9_duty import DB9, failed_cleanup
from duty_journal import record, replay

VERSION = "PostgreSQL 17.0 (db9-server 0.1.0-abc123 2026-12-15 on TiKV)"


def reply(*rows, tag=None):
    return dict(tag=tag or "SELECT " + str(len(rows)), rows=list(rows), notices=[])


def scripted(responses):
    calls = iter(responses)
    return DB9(lambda *_: next(calls), "test_table")


class DB9Test(unittest.TestCase):
    def test_lost_create_ack_does_not_authorize_drop_and_cleanup_errors_are_sanitized(self):
        class Session:
            def close(self):
                pass

        sessions = {key: Session() for key in "AB"}
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            calls = []

            def execute(actor, command):
                calls.append((actor, command))
                if command.startswith("DROP"):
                    raise ConnectionError("sensitive connection details")
                return reply([1])

            failed_cleanup(folder, sessions, "example", "creating", execute)
            self.assertEqual(len(calls), 1)
            self.assertTrue(calls[0][1].startswith("SELECT"))
            self.assertEqual(json.loads((folder / "cleanup.json").read_bytes())["cleanup"], "unconfirmed")
            failed_cleanup(folder, sessions, "example", "created", execute)
            self.assertEqual(calls[1:], [("O", "DROP TABLE example")])
            self.assertEqual(json.loads((folder / "cleanup.json").read_bytes()),
                             dict(table="example", last_state="created", cleanup="unconfirmed",
                                  error_type="ConnectionError"))

    def test_product_tls_and_distinct_sessions_before_ddl(self):
        def identities(version=VERSION, pids=(1, 2, 3), secure=True):
            return [r for pid in pids for r in
                    (reply(tag="SET"), reply([version, pid]), reply([secure, "TLSv1.3"]))]

        self.assertEqual(scripted(identities()).verify(), VERSION)
        for rows in (identities("PostgreSQL 17.0"), identities(pids=(1, 2, 2)), identities(secure=1)):
            with self.assertRaises(ValueError):
                scripted(rows).verify()

    def test_new_transaction_and_effective_isolation(self):
        def begin(txid=12, level="repeatable read", pid=9):
            return [reply(tag="BEGIN"), reply([level]), reply([pid, txid])]

        for retry in (begin(), begin(13, "read committed"), begin(13, pid=8)):
            db = scripted(begin() + retry)
            db.sessions["A"] = 9
            db.begin("A", "rr")
            with self.assertRaises(ValueError):
                db.begin("A", "rr")

    def test_staggered_duty_depends_on_second_read_and_commit_tag(self):
        def run_case(mode, doctor1, *, ack="COMMIT", duplicate=False):
            level = "repeatable read" if mode == "rr" else "read committed"
            active = [[1, 1], [2, 1]]
            first = [[1, 0], [2, 1]]
            second = [[1, doctor1], [1 if duplicate else 2, 0]]
            db = scripted([
                reply(tag="INSERT 0 2"), reply(*active),
                reply(tag="BEGIN"), reply([level]), reply([9, 101]), reply(tag="UPDATE 1"),
                reply(tag="BEGIN"), reply([level]), reply([8, 102]), reply(tag="UPDATE 1"),
                reply(*first), reply(tag=ack), reply(*second), reply(tag="COMMIT" if doctor1 else "ROLLBACK"),
                reply(*([[1, 0], [2, 0]] if doctor1 else first)), reply(tag="DELETE 2")])
            db.sessions = {"A": 9, "B": 8}
            return db.capture("staggered", mode, dict(schedule="staggered", doctors=2))

        self.assertEqual(run_case("rr", 1)[1]["final_on_duty"], [])
        self.assertEqual(run_case("rc", 0)[1]["final_on_duty"], [2])
        for args in (dict(doctor1=0), dict(doctor1=True), dict(doctor1=1, ack="ROLLBACK"),
                     dict(doctor1=1, duplicate=True)):
            with self.assertRaises(ValueError):
                run_case("rr", **args)

    def test_journal_rejects_incomplete_or_reordered_calls_without_using_a_driver(self):
        def one_commit(invoke, table, plans):
            return invoke("B", "COMMIT")

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "calls.jsonl"
            with path.open("w", encoding="utf-8") as log:
                record(log, lambda *_: reply(tag="COMMIT"))("B", "COMMIT")
            self.assertEqual(replay(path, one_commit, "", {}), reply(tag="COMMIT"))
            sent, received = [json.loads(line) for line in path.read_bytes().splitlines()]
            for changes in ([sent], [dict(sent, actor="A"), received], [sent, dict(received, end_ns=-1)],
                            [sent, received, sent], [sent, dict(received, failure="ConnectionError")]):
                path.write_text("\n".join(map(json.dumps, changes)), encoding="utf-8")
                with self.assertRaises(ValueError):
                    replay(path, one_commit, "", {})

    def test_unacknowledged_commit_is_not_retried_or_logged_with_driver_details(self):
        calls = []

        def fail(actor, command):
            calls.append([actor, command])
            raise ConnectionError("sensitive connection details")

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "calls.jsonl"
            with path.open("w", encoding="utf-8") as log, self.assertRaises(ConnectionError):
                record(log, fail)("A", "COMMIT")
            self.assertEqual(calls, [["A", "COMMIT"]])
            self.assertNotIn("sensitive", path.read_text(encoding="utf-8"))
            with self.assertRaises(ValueError):
                replay(path, lambda fn, *_: fn("A", "COMMIT"), "", {})
