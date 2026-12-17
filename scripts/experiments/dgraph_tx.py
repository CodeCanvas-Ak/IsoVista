"""DQL HTTP transactions for the disposable Dgraph duty experiment."""
import json

ABORT_MESSAGE = "rpc error: code = Aborted desc = Transaction has been aborted. Please retry"


class Conflict(RuntimeError):
    """A confirmed server abort at commit, never a transport or parsing error."""


class Tx:
    def __init__(self, post):
        self._post = post
        self.start_ts = None
        self.keys = []
        self.preds = []
        self.state = "open"

    def _call(self, op, body, kind="application/json"):
        if self.state != "open":
            raise RuntimeError(f"Transaction is {self.state}")
        path = "/" + op
        if self.start_ts is not None:
            path += f"?startTs={self.start_ts}"
        # Fail closed. In particular, do not issue a discard after a lost commit reply.
        self.state = "unknown"
        if op == "abort":
            path = f"/commit?startTs={self.start_ts}&abort=true"
        reply = self._post(path, body, kind)
        errors = reply.get("errors")
        if errors:
            if (op == "commit" and len(errors) == 1 and errors[0].get("message") == ABORT_MESSAGE
                    and "data" not in reply and "extensions" not in reply):
                self.state = "aborted"
                raise Conflict(ABORT_MESSAGE)
            raise RuntimeError(f"Dgraph {op} failed: {errors}")
        if op == "abort":
            if reply.get("code") != "Success":
                raise RuntimeError("Unconfirmed discard")
            self.state = "aborted"
            return
        txn = reply.get("extensions", {}).get("txn", {})
        start = txn.get("start_ts")
        if (type(start) is not int or start <= 0 or self.start_ts not in (None, start)
                or txn.get("aborted") or (op != "commit" and txn.get("commit_ts"))):
            raise RuntimeError(f"Invalid transaction context for {op}")
        self.start_ts = start
        data = reply.get("data")
        if not isinstance(data, dict) or (op != "query" and data.get("code") != "Success"):
            raise RuntimeError(f"Invalid Dgraph {op} response")
        if op == "commit":
            commit = txn.get("commit_ts")
            if type(commit) is not int or commit <= start:
                raise RuntimeError("Unconfirmed commit")
            self.state = "committed"
            return commit
        if op == "mutate":
            for field, dest in (("keys", self.keys), ("preds", self.preds)):
                values = txn.get(field)
                if not isinstance(values, list) or not values or not all(isinstance(v, str) and v for v in values):
                    raise RuntimeError(f"Invalid Dgraph mutation {field}")
                dest.extend(v for v in values if v not in dest)
        self.state = "open"
        return data

    def query(self, dql):
        return self._call("query", dql, "application/dql")

    def mutate(self, mutation):
        return self._call("mutate", json.dumps(mutation))

    def commit(self):
        if not self.keys:
            raise RuntimeError("No mutation keys to commit")
        return self._call("commit", json.dumps({"keys": self.keys, "preds": self.preds}))

    def abort(self):
        if self.start_ts is None:
            raise RuntimeError("No transaction to discard")
        self._call("abort", "{}")
