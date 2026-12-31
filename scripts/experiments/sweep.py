"""Preview a register sweep or materialize deterministic Java plans for the SI runner."""

import argparse
import hashlib
import itertools
import json
import re
import subprocess
from pathlib import Path

import yaml

from evidence import load, sha256
from capture import ISOLATIONS
from protocol import check_group
from run import JAR, ROOT, docker_json, fields, positive, run, write_json

PROPERTIES = {"sessions": "session", "txns_per_session": "transaction", "ops_per_txn": "operation",
              "read_ratio": "readproportion", "key_space": "key", "distribution": "distribution", "seed": "seed"}


def normalize(point):
    for key in ("sessions", "txns_per_session", "ops_per_txn", "key_space"):
        if not positive(point[key]) or point[key] >= 2**31:
            raise ValueError(f"Invalid {key}")
    if point["sessions"] * point["txns_per_session"] * point["ops_per_txn"] >= 2**31:
        raise ValueError("Too many operations in a plan")
    if type(point["seed"]) is not int or not -2**63 <= point["seed"] < 2**63:
        raise ValueError("Invalid seed")
    ratio = point["read_ratio"]
    if type(ratio) not in (int, float) or not 0 <= ratio <= 1:
        raise ValueError("Invalid read ratio")
    if point["distribution"] not in ("uniform", "zipf", "hotspot"):
        raise ValueError("Unknown distribution")
    point = dict(point, read_ratio=float(ratio) or 0.0)
    if point.get("sampling", "legacy") not in ("legacy", "split"):
        raise ValueError("Unknown sampling mode")
    if point.get("sampling") == "legacy":
        del point["sampling"]  # Preserve the original sweep identity.
    return point


def expand_sweep(config):
    fields(config, ("schema_version", "image", "benchmark", "capture", "sweep", "expected",
                    "budget", "repeats", "checkers"), "sweep experiment")
    workload, capture, axes = config["benchmark"], config["capture"], config["sweep"]
    fields(workload, ("id", "seed", "params"), "benchmark")
    required = PROPERTIES.keys() - {"seed"}
    if isinstance(workload["params"], dict) and "sampling" in workload["params"]:
        required.add("sampling")
    fields(workload["params"], required, "params")
    fields(capture, ("db_type", "db_isolation", "connection_ref", "executions_per_plan"), "capture")
    fields(config["budget"], ("timeout_ms", "cpus", "memory_mib"), "budget")
    if (config["schema_version"] != 2 or workload["id"] != "rw-register" or config["expected"] != "unknown"
            or not isinstance(config["image"], str) or not config["image"]):
        raise ValueError("Expected a v2 register sweep with unknown verdicts and a Docker image")
    if (capture["db_type"] != "POSTGRES-SAVE" or capture["db_isolation"] not in ISOLATIONS
            or not isinstance(capture["connection_ref"], str)
            or not re.fullmatch("[a-z][a-z0-9_]{0,47}", capture["connection_ref"])):
        raise ValueError("Invalid PostgreSQL capture")
    if not all(map(positive, [capture["executions_per_plan"], config["repeats"], *config["budget"].values()])):
        raise ValueError("Execution counts and limits must be positive integers")
    check_group(config["checkers"], capture=True)
    if not isinstance(axes, dict) or not axes or axes.keys() - PROPERTIES.keys() - {"sampling"}:
        raise ValueError("Missing or unknown sweep axis")
    if any(not isinstance(axis, list) or not axis for axis in axes.values()):
        raise ValueError("Each axis requires at least one value")
    defaults = normalize(dict(workload["params"], seed=workload["seed"]))
    points = {}
    for values in itertools.product(*axes.values()):
        point = normalize({**defaults, **dict(zip(axes, values))})
        identity = hashlib.sha256(json.dumps(point, sort_keys=True).encode()).hexdigest()[:20]
        if identity in points:
            raise ValueError(f"Duplicate parameter combination {point}")
        points[identity] = point
    return points


def counts(config, points):
    captures = len(points) * config["capture"]["executions_per_plan"]
    jobs = captures * len(config["checkers"]) * config["repeats"]
    return {"plans": len(points), "captures": captures, "checks": jobs,
            "serial_check_budget_ms": jobs * config["budget"]["timeout_ms"]}


def generate(directory, point, image, *, histories=1):
    directory.mkdir(parents=True)
    properties = "".join(f"workload.{key}={point[name]}\n" for name, key in PROPERTIES.items())
    if histories != 1:
        properties += f"workload.history={histories}\n"
    if point.get("sampling") == "split":
        properties += "workload.sampling=split\n"
    (directory / "workload.properties").write_text(properties, encoding="ascii")
    subprocess.run(["docker", "run", "--rm", "--network", "none", "--entrypoint", "java",
                    "--mount", f"type=bind,source={directory},target=/out", image, "-jar", JAR,
                    "--save-plans", "/out/generated", "/out/workload.properties"],
                   check=True, timeout=120, stdout=subprocess.DEVNULL)


def verify_generated(point, plan, record, *, index=1):
    doc = load(plan)
    params = dict(sessions=point["sessions"], transactions=point["txns_per_session"],
                  operations=point["ops_per_txn"], readRatio=point["read_ratio"], keys=point["key_space"],
                  distribution=point["distribution"], seed=point["seed"])
    generator = "general/v1"
    if point.get("sampling") == "split":
        params["sampling"] = "split"
        generator = "general/v2"
    if doc["generator"] != generator:
        raise ValueError(f"Generated plan mismatch for {plan.parent.parent.name}: "
                         f"expected {generator}, image returned {doc['generator']}")
    if (record["plan_sha256"] != sha256(plan) or record["seed"] != point["seed"]
            or record["file"] != plan.name or record["history_index"] != index
            or doc["historyIndex"] != index or doc["instanceId"] != record["instance_id"]
            or doc["version"] != 1 or doc["template"] != "rw-register/v1" or doc["waits"] != []
            or doc["parameters"] != params):
        raise ValueError(f"Generated plan mismatch for {plan.parent.parent.name}")


def execute(path, target, pilot=False, resume=False):
    config = yaml.safe_load(path.read_text(encoding="utf-8"))
    points = expand_sweep(config)
    if pilot:
        points = dict(list(points.items())[:1])
    print(json.dumps({**counts(config, points), "points": points}, indent=2), flush=True)
    if target is None:
        return 0

    target = target.resolve()
    relative = target.relative_to(ROOT)
    image = docker_json("image", "inspect", config["image"])[0]["Id"]
    index = {"config_sha256": sha256(path), "image_id": image, "sweep_sha256": sha256(Path(__file__)),
             "points": points, "plans": {}}
    source = config["capture"]
    matrix = {key: config[key] for key in ("schema_version", "budget", "checkers", "repeats")}
    matrix.update(image=image, capture={k: source[k] for k in ("db_type", "connection_ref")}, cases=[])
    if not resume:
        target.mkdir(parents=True)
        (target / "sweep.yaml").write_bytes(path.read_bytes())
    for name, point in points.items():
        directory = target / "generation" / name
        if not resume:
            generate(directory, point, image)
        record = load(directory / "generated/manifest.jsonl")
        plan = directory / "generated/point-1-history-1.json"
        verify_generated(point, plan, record)
        index["plans"][name] = record
        for number in range(1, source["executions_per_plan"] + 1):
            matrix["cases"].append({"id": f"p-{name}-{number}", "db_isolation": source["db_isolation"],
                                    "plan": (relative / plan.relative_to(target)).as_posix(), "expected": "unknown"})
    expanded = target / "expanded.yaml"
    if resume:
        if (load(target / "matrix.json") != index or sha256(target / "sweep.yaml") != index["config_sha256"]
                or yaml.safe_load(expanded.read_text(encoding="utf-8")) != matrix
                or not (target / "experiment/manifest.json").exists()):
            raise ValueError("Cannot resume a changed or incomplete sweep")
    else:
        write_json(target / "matrix.json", index)
        expanded.write_text(yaml.safe_dump(matrix, sort_keys=False), encoding="utf-8")
    return run(expanded, target / "experiment", resume)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config", type=Path)
    parser.add_argument("--output", type=Path, help="New directory under the checkout. Omit for offline preview.")
    parser.add_argument("--pilot", action="store_true", help="Use only the first parameter combination")
    parser.add_argument("--resume", action="store_true")
    args = parser.parse_args()
    if args.resume and not args.output:
        parser.error("--resume requires --output")
    raise SystemExit(execute(args.config, args.output, args.pilot, args.resume))
