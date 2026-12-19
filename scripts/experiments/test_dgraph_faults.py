import json
import unittest
from copy import deepcopy
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread

from dgraph_cluster import ALL, VERSION
from dgraph_faults import check_stopped, verify_groups, verify_receipt
from dgraph_http import disconnect
from dgraph_tx import Tx


def snapshot(down=None):
    groups, health = {}, []
    for i, node in enumerate(ALL):
        gid = i // 3 + 1
        key = str(i + 1)
        address = node + ":7080"
        group = groups.setdefault(str(gid), dict(members={}, tablets={}))
        leader = i == 0 or i == (4 if down else 3)
        group["members"][key] = dict(addr=address, id=key, groupId=gid, leader=leader, learner=False)
        health.append(dict(address=address, group=str(gid), version=VERSION, instance="alpha",
                           status="unhealthy" if node == down else "healthy"))
    for gid, field in enumerate(["0-doctor", "0-active"], 1):
        groups[str(gid)]["tablets"][field] = dict(predicate=field, groupId=gid, readOnly=False, remove=False)
    return dict(state=dict(cid="cluster", groups=groups), health=health)


class DgraphFaultTest(unittest.TestCase):
    def test_survivors_elect_a_leader_for_the_same_tablets(self):
        before, after = snapshot(), snapshot("a3")
        self.assertEqual(verify_groups(after, before, "a3"), {"1": "a0", "2": "a4"})
        for key, value in (("leader", True), ("learner", True), ("groupId", 1), ("addr", "a4:7080")):
            bad = deepcopy(after)
            bad["state"]["groups"]["2"]["members"]["4"][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                verify_groups(bad, before, "a3")
        for case in ("missing", "duplicate", "stale", "wrong_version"):
            bad = deepcopy(after)
            if case == "missing":
                bad["health"].pop(3)
            elif case == "duplicate":
                bad["health"].append(dict(bad["health"][4], status="unhealthy"))
            elif case == "stale":
                bad["health"][3]["status"] = "healthy"
            else:
                bad["health"][3]["version"] = "unexpected"
            with self.subTest(case=case), self.assertRaises(ValueError):
                verify_groups(bad, before, "a3")

    def test_distinct_writable_tablets_and_cluster_identity_required(self):
        before = snapshot()
        for case in ("moved", "moving", "wrong_cluster", "new_member"):
            bad = snapshot()
            groups = bad["state"]["groups"]
            if case == "moved":
                tablet = groups["2"]["tablets"].pop("0-active")
                groups["1"]["tablets"]["0-active"] = dict(tablet, groupId=1)
            elif case == "moving":
                groups["1"]["tablets"]["0-doctor"]["readOnly"] = True
            elif case == "wrong_cluster":
                bad["state"]["cid"] = "other"
            else:
                members = groups["2"]["members"]
                members["7"] = dict(members.pop("4"), id="7")
            with self.subTest(case=case), self.assertRaises(ValueError):
                verify_groups(bad, before)

    def test_intended_leader_really_stopped(self):
        state = dict(host="a3", status="exited", exit_code=137, oom=False)
        check_stopped(state, "a3")
        for change in (dict(host="a4"), dict(status="running"), dict(exit_code=0), dict(oom=True)):
            with self.assertRaises(ValueError):
                check_stopped(dict(state, **change), "a3")

    def test_real_socket_closes_only_after_forwarding_one_commit(self):
        requests = []
        response = dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=6, commit_ts=8)))

        class Upstream(BaseHTTPRequestHandler):
            def do_POST(self):
                requests.append((self.path, self.rfile.read(int(self.headers["Content-Length"]))))
                self.send_response(200)
                self.end_headers()
                self.wfile.write(json.dumps(response).encode())

            def log_message(self, *args):
                pass

        with HTTPServer(("127.0.0.1", 0), Upstream) as server:
            server.timeout = 5
            thread = Thread(target=server.handle_request)
            thread.start()
            receipt = disconnect("127.0.0.1:" + str(server.server_port), "/commit?startTs=6", "{}", "application/json")
            thread.join(5)
        self.assertEqual(requests, [("/commit?startTs=6", b"{}")])
        self.assertEqual(verify_receipt(receipt, 6), 8)
        for bad in (dict(receipt, status=400), dict(receipt, client_error=""),
                    dict(receipt, upstream=dict(response, errors=["aborted"]))):
            with self.assertRaises(ValueError):
                verify_receipt(bad, 6)
        with self.assertRaises(ValueError):
            verify_receipt(receipt, 5)

    def test_lost_commit_cannot_be_retried_or_discarded(self):
        calls = []

        def post(path, body, kind):
            calls.append(path)
            if path == "/mutate":
                return dict(data=dict(code="Success"), extensions=dict(txn=dict(start_ts=6, keys=["k"], preds=["p"])))
            raise ConnectionResetError()

        tx = Tx(post)
        tx.mutate({"set": []})
        with self.assertRaises(ConnectionResetError):
            tx.commit()
        self.assertEqual(tx.state, "unknown")
        for action in (tx.commit, tx.abort):
            with self.assertRaises(RuntimeError):
                action()
        self.assertEqual(calls, ["/mutate", "/commit?startTs=6"])
