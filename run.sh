#!/bin/bash

# Check if the environment variable VITE_BACKEND_URL is set
if [ -z "${VITE_BACKEND_URL}" ]; then
    echo "VITE_BACKEND_URL is not set. Default to http://127.0.0.1:8000/"
else
    # Replace the backend url with VITE_BACKEND_URL
    echo "VITE_BACKEND_URL is set to ${VITE_BACKEND_URL}."

    python3 - <<'PY'
import os
from pathlib import Path

for asset in Path("dist/assets").glob("*.js"):
    source = asset.read_text(encoding="utf-8")
    if "http://127.0.0.1:8000/" in source:
        import json

        default = json.dumps("http://127.0.0.1:8000/")
        url = json.dumps(os.environ["VITE_BACKEND_URL"].rstrip("/") + "/")
        asset.write_text(source.replace(default, url), encoding="utf-8")
PY

    echo "Backend url replacement complete."
fi


# Start the frontend process
python3 -m http.server 8080 --directory dist &

# Start the backend process
python3 backend/main.py &

wait -n

# Exit with status of process that exited first
exit $?
