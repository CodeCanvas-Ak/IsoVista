"""Line-oriented HTTP bridge. Runs inside the first Alpha's network namespace."""
import json
import sys
from urllib.request import Request, urlopen

for line in sys.stdin:
    host, path, body, kind = json.loads(line)
    try:
        request = Request("http://" + host + path, None if body is None else body.encode(),
                          {"Content-Type": kind})
        with urlopen(request, timeout=45) as response:
            result = json.load(response)
        print(json.dumps({"response": result}), flush=True)
    except Exception as exc:
        print(json.dumps({"error": str(exc)}), flush=True)
