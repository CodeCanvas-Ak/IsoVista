"""Run a workload's default instance through the packaged CLI in an isolated container."""

import argparse
import json
import shutil
import subprocess
from pathlib import Path

import yaml

from analyze import sha256
from protocol import CATALOG
from run import JAR, ROOT, docker_json, write_json

WORKLOADS = ROOT / "benchmarks/workloads"


def select(name, override=None):
    manifests = {p.parent.name: p for p in WORKLOADS.glob("*/benchmark.yaml")}
    if name not in manifests:
        raise ValueError(f"Unknown workload: {name}")
    path = manifests[name]
    spec = yaml.safe_load(path.read_text(encoding="utf-8"))
    instance = spec["default"]
    mode = instance["mode"]
    if (spec["version"] != 1 or spec["id"] != name or mode not in spec["capabilities"]
            or (spec["model"], spec["format"], mode) not in {
                ("kv-rw", "text", "execute"), ("kv-list", "elle", "import")}):
        raise ValueError(f"Unsupported workload contract: {name}")
    config = instance["checker"] if override is None else override
    entries = [e for e in json.loads(CATALOG.read_text(encoding="utf-8")) if e["config"] == config]
    if len(entries) != 1 or spec["format"] not in entries[0]["formats"]:
        raise ValueError(f"Incompatible checker {config} for {name} ({spec['format']})")
    source = ROOT / instance["input"]
    if not source.is_file() or not source.resolve().is_relative_to(ROOT):
        raise ValueError("Expected an input from this checkout")
    if mode == "execute":
        plan = json.loads(source.read_bytes())
        operations = [op for session in plan["sessions"] for txn in session["transactions"]
                      for op in txn["operations"]]
        template = "ycsb/v1" if name == "ycsb" else "rw-register/v1"
        if name == "ycsb" and (plan["parameters"].get("workload") != "ycsb"
                               or any(len(t["operations"]) != 1 for s in plan["sessions"] for t in s["transactions"])):
            raise ValueError("Expected single-record YCSB transactions")
        if (plan["template"] != template or not operations
                or spec["initial_state"] != "preloaded_zero"
                or any(op["type"].lower() not in spec["operations"] for op in operations)):
            raise ValueError(f"Plan does not match the operations of {name}")
    elif source.suffix != ".edn" or set(spec["operations"]) != {"read", "append"}:
        raise ValueError("Expected an EDN list-append history")
    return path, spec, entries[0], source


def execute(name, override, image, output):
    manifest, spec, checker, source = select(name, override)
    image_id = docker_json("image", "inspect", image)[0]["Id"]
    instance = spec["default"]
    expected = instance["expected"] if instance["checker"] == checker["config"] else "unknown"
    output.mkdir(parents=True)
    shutil.copyfile(manifest, output / "benchmark.yaml")
    snapshot = output / ("input" + source.suffix)
    shutil.copyfile(source, snapshot)
    digest = sha256(snapshot)
    write_json(output / "instance.json", {"image_id": image_id, "workload": name, "checker": checker,
                                         "expected": expected, "input": snapshot.name, "sha256": digest})
    settings = ["checker.isolation=" + checker["config"], "history.type=" + spec["format"],
                "output.path=/out", "output.run_id=run_default", "profiler.enable=true"]
    flags = []
    if instance["mode"] == "execute":
        settings += ["db.type=H2", "db.url=jdbc:h2:mem:workload", "db.username=sa", "db.password=",
                     "db.isolation=TRANSACTION_READ_COMMITTED", "workload.skipgeneration=false"]
        flags = ["--execute-plan", "/out/" + snapshot.name, "--sha256", digest]
    else:
        settings += ["db.type=NONE", "workload.skipgeneration=true", "history.path=/out/" + snapshot.name]
    (output / "default.properties").write_text("\n".join(settings) + "\n", encoding="ascii")
    command = ["docker", "run", "--rm", "--network", "none", "--init", "--workdir", "/tmp",
               "--env", "ISOVISTA_ROOT=/app", "--mount", f"type=bind,source={output},target=/out",
               "--entrypoint", "timeout", image_id, "-k", "1s", "240s", "java", "-jar", JAR,
               *flags, "/out/default.properties"]
    with (output / "console.log").open("wb") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True)
    record = json.loads((output / "run_default/run.json").read_bytes())
    if instance["mode"] == "execute":
        captures = record["captures"]
        matched = (len(captures) == 1 and captures[0]["plan_sha256"] == digest
                   and captures[0]["history_sha256"] == record["history_sha256"])
    else:
        matched = record["history_source_sha256"] == digest
    checks = record["checker_results"]
    if (not matched or record["status"] != "completed" or len(checks) != 1
            or checks[0]["checker"] != checker["checker"] or checks[0]["isolation"] != checker["config"]
            or checks[0]["resolved_isolation"] != checker["isolation"]
            or checks[0]["history_sha256"] != record["history_sha256"]):
        raise ValueError("Input or checker mismatch in archived Java run")
    actual = checks[0]["status"]
    print(f"{name} {checker['checker']} expected={expected} actual={actual}")
    return 0 if actual in ("accept", "reject") and expected in ("unknown", actual) else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workload")
    parser.add_argument("--checker", help="Override the default checker.isolation selection")
    parser.add_argument("--image", default="isovista:ser")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        raise SystemExit(execute(args.workload, args.checker, args.image, args.output.resolve()))
    except ValueError as error:
        parser.error(str(error))
