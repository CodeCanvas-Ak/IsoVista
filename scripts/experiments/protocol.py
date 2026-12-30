"""Register checker contracts shared by scheduling and offline verification."""

import json
from pathlib import Path


CAPTURE_INPUTS = ("plan", "schedule", "constraints")


def register_capabilities(entries):
    """Expose only catalog entries approved for text register comparisons."""
    capabilities = {}
    configs = set()
    names = set()
    for entry in entries:
        config = entry["config"]
        name = entry["checker"]
        if config in configs:
            raise ValueError(f"Duplicate isolation config: {config}")
        configs.add(config)
        if entry["registerComparison"] is False:
            continue
        if (entry["registerComparison"] is not True or entry["isolation"] not in ("SNAPSHOT_ISOLATION", "SERIALIZABLE")
                or "text" not in entry["formats"] or len(entry["counterexamples"]) != 1
                or entry["counterexamples"][0] not in ("dot", "svg", "none") or name.lower() in names):
            raise ValueError(f"Invalid register comparison entry: {config}")
        names.add(name.lower())
        capabilities[name] = {"isolation": config, "resolved_isolation": entry["isolation"],
                              "model": "rw-register", "format": "text", "requires_unique_writes": True,
                              "counterexample": entry["counterexamples"][0]}
    if not capabilities:
        raise ValueError("No register implementations in checker catalog")
    return capabilities


CATALOG = Path(__file__).resolve().parents[2] / "src/main/resources/isovista-checkers.json"
CAPABILITIES = register_capabilities(json.loads(CATALOG.read_text(encoding="utf-8")))
CHECKERS = {name: entry["isolation"] for name, entry in CAPABILITIES.items()}


def check_group(checkers, *, capture=False):
    if (not isinstance(checkers, list) or not checkers
            or any(not isinstance(name, str) or name not in CHECKERS for name in checkers)):
        raise ValueError("Unsupported register checker selection")
    if len(checkers) != len(set(checkers)):
        raise ValueError("Duplicate checker")
    levels = {CAPABILITIES[name]["resolved_isolation"] for name in checkers}
    if len(levels) != 1:
        raise ValueError("All checkers must verify the same isolation level")
    if capture and not levels <= {"SNAPSHOT_ISOLATION", "SERIALIZABLE"}:
        raise ValueError("Capture cases require snapshot isolation or serializability checkers")


def viper_hash_seed(config):
    if "viper_hash_seed" not in config:
        return None
    seed = config["viper_hash_seed"]
    if "Viper" not in config["checkers"] or type(seed) is not int or not 1 <= seed <= 4294967295:
        raise ValueError("viper_hash_seed requires Viper and an integer from 1 to 4294967295")
    return seed


def verify_checker(record, job):
    checks = record["checker_results"]
    expected = CAPABILITIES[job["checker"]]
    if (record["status"] != "completed" or len(checks) != 1 or checks[0]["checker"] != job["checker"]
            or checks[0]["isolation"] != expected["isolation"]
            or checks[0]["resolved_isolation"] != expected["resolved_isolation"]
            or not record["history_sha256"] or checks[0]["history_sha256"] != record["history_sha256"]):
        raise ValueError(f"Unexpected checker, isolation or parsed history for {job['id']}")
    return checks[0]
