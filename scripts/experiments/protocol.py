"""SI register checker contracts shared by scheduling and offline verification."""

CHECKERS = {
    "PolySI": "SNAPSHOT_ISOLATION",
    "SMT_SI": "POLYSI+_SNAPSHOT_ISOLATION",
    "Viper": "VIPER_SNAPSHOT_ISOLATION",
}
CAPABILITIES = {
    name: {"isolation": isolation, "resolved_isolation": "SNAPSHOT_ISOLATION",
           "model": "rw-register", "format": "text", "requires_unique_writes": True,
           "counterexample": "none" if name == "Viper" else "dot"}
    for name, isolation in CHECKERS.items()
}


def verify_checker(record, job):
    checks = record["checker_results"]
    expected = CAPABILITIES[job["checker"]]
    if (record["status"] != "completed" or len(checks) != 1 or checks[0]["checker"] != job["checker"]
            or checks[0]["isolation"] != expected["isolation"]
            or checks[0]["resolved_isolation"] != expected["resolved_isolation"]
            or not record["history_sha256"] or checks[0]["history_sha256"] != record["history_sha256"]):
        raise ValueError(f"Unexpected checker, isolation or parsed history for {job['id']}")
    return checks[0]
