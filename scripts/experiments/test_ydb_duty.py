import unittest

from ydb_duty import MODE, YDB


class YDBTest(unittest.TestCase):
    def session(self, *responses):
        calls = iter(responses)
        db = YDB(lambda *_: dict(session="a" * 64, tx="b" * 64, **next(calls)), "example")
        db.begin("B")
        return db

    def test_only_confirmed_native_lock_abort_can_retry(self):
        aborted = dict(status=400040, issues=[2001, 0], unsupported=False)
        for reply in (dict(aborted, status=400170), dict(aborted, issues=[0]), dict(aborted, issues=[2001.0]),
                      dict(ack="COMMIT"), dict(aborted, ack="COMMIT")):
            with self.assertRaises(ValueError):
                self.session(dict(mode=MODE), reply).call("B", "COMMIT", abort=True)
        db = self.session(dict(mode=MODE), aborted, dict(mode=MODE))
        db.call("B", "COMMIT", abort=True)
        self.assertFalse(db.active)
        with self.assertRaises(ValueError):
            db.begin("B")

    def test_rejects_session_switch_and_wrong_transaction(self):
        for changed in (dict(session="c" * 64), dict(tx="d" * 64)):
            db = self.session(dict(mode=MODE))
            ack = dict(session="a" * 64, tx="b" * 64, ack="COMMIT")
            ack.update(changed)
            db.invoke = lambda *_: ack
            with self.assertRaises(ValueError):
                db.call("B", "COMMIT")
