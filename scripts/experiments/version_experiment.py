"""Generate a version-order capture matrix, including a fixed-WW serial control."""
import argparse
import hashlib
import json
from pathlib import Path

import yaml

import directed
import version_order as vo
from protocol import CAPABILITIES, check_group


def generate(doc, directory, image, level, checkers, limit, repeats):
    check_group(checkers, capture=True)
    if type(repeats) is not int or repeats < 1 or type(limit) is not int or not 1 <= limit <= vo.MAX_ORDERS:
        raise ValueError("Expected positive repeats and 1..64 captures of version orders")
    p = vo.parse(doc)
    choices = vo.feasible(p, level)
    cost, sequence, serial = vo.nearest(p, choices[0])
    # Finish both bounded searches before materializing any experiment files.
    predictions = vo.predictions(p)
    serial_predictions = vo.predictions(serial)
    spec = CAPABILITIES[checkers[0]]["resolved_isolation"]
    config = dict(schema_version=2, image=image, capture=dict(db_type="POSTGRES-SAVE", connection_ref="pg_test"),
                  budget=dict(timeout_ms=240000, cpus=1, memory_mib=2048), repeats=repeats, checkers=checkers,
                  input_sha256={}, cases=[])
    directory = directory.resolve()
    directory.mkdir(parents=True, exist_ok=False)

    def save(name, value):
        path = directory / (name + ".json")
        data = directed.compact(value) + b"\n"
        path.write_bytes(data)
        return path.as_posix(), hashlib.sha256(data).hexdigest()

    constraints, digest = save("constraints", doc)
    plan, plan_hash = save("plan", vo.compile_plan(p))
    selected = min(limit, len(choices))
    for name in ["directed", "serial"] + [f"order-{i}" for i in range(2, selected + 1)]:
        _, _, gates = vo.variant(p, level, name)
        proof = serial_predictions if name == "serial" else predictions
        path, gate_hash = save(name, gates)
        config["input_sha256"][name] = dict(plan=plan_hash, schedule=gate_hash, constraints=digest)
        config["cases"].append(dict(id=name, expected=proof[spec]["expected"],
                                    db_isolation=level, plan=plan, schedule=path, constraints=constraints))
    (directory / "experiment.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
    return dict(**vo.coverage(p, choices), selected=selected, versions=choices[0],
                serial_order=sequence, minimum_changed_reads=cost, predictions=predictions)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("constraints", type=Path)
    parser.add_argument("--target", choices=[directed.RC, directed.RR], default=directed.RC)
    parser.add_argument("--image", required=True)
    parser.add_argument("--checkers", nargs="+", default=["PolySER", "SMT_SER"])
    parser.add_argument("--orders", type=int, default=1)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = generate(json.loads(args.constraints.read_bytes()), args.output, args.image, args.target,
                          args.checkers, args.orders, args.repeats)
    except ValueError as exc:
        parser.error(str(exc))
    print(json.dumps(result, indent=2))
