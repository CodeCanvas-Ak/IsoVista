"""HTTP bridge for the disposable Dgraph cluster, including a one-shot commit fault."""
import json
import sys
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.request import Request, urlopen


def disconnect(host, path, body, kind):
    """Forward a real commit, then close the client socket without a status line."""
    if not path.startswith("/commit?startTs=") or not path.split("=")[1].isdigit():
        raise ValueError("Expected one commit")
    receipt = {}

    class Relay(BaseHTTPRequestHandler):
        timeout = 10

        def do_POST(self):
            payload = self.rfile.read(int(self.headers["Content-Length"]))
            if self.path != path or payload != body.encode() or self.headers["Content-Type"] != kind:
                raise ValueError("Proxy request differs from client")
            upstream = HTTPConnection(host, timeout=45)
            try:
                upstream.request("POST", self.path, payload, {"Content-Type": kind})
                with upstream.getresponse() as response:
                    receipt.update(status=response.status, upstream=json.load(response))
            finally:
                upstream.close()
            # HTTPServer closes this connection on return. No HTTP bytes go back to the writer.

    with HTTPServer(("127.0.0.1", 0), Relay) as proxy:
        proxy.timeout = 10
        client = HTTPConnection(*proxy.server_address, timeout=10)
        try:
            client.request("POST", path, body, {"Content-Type": kind})
            proxy.handle_request()
            client.getresponse()
        except RemoteDisconnected:
            if receipt.get("status") == 200:
                return dict(receipt, client_error="RemoteDisconnected")
            raise
        finally:
            client.close()
    raise RuntimeError("Client received a response")


def send(host, path, body, kind, cut=False):
    if cut:
        return disconnect(host, path, body, kind)
    request = Request("http://" + host + path, None if body is None else body.encode(), {"Content-Type": kind})
    with urlopen(request, timeout=45) as response:
        if path.startswith("/moveTablet?"):
            return response.read().decode()
        return json.load(response)


if __name__ == "__main__":
    for line in sys.stdin:
        try:
            print(json.dumps({"response": send(*json.loads(line))}), flush=True)
        except Exception as exc:
            print(json.dumps({"error": str(exc)}), flush=True)
