"""Rebuild register comparison figures and report from saved experiment measurements."""

import argparse
import csv
import hashlib
import json
import statistics
from collections import Counter
from pathlib import Path

import matplotlib
import yaml

from protocol import CAPABILITIES, CAPTURE_INPUTS, check_group, verify_checker, viper_hash_seed

matplotlib.use("Agg")
import matplotlib.pyplot as plt

VERDICTS = {"accept", "reject"}
METRICS = ("wall_ms", "checker_ms", "peak_cgroup_bytes", "cpu_ms")
STATUSES = VERDICTS | {"timeout", "oom", "error", "skipped"}


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_limits(actual, budget):
    return (actual.get("memory_bytes") == budget["memory_mib"] * 1024 ** 2
            and actual.get("swap_bytes") == 0
            and (actual.get("cpu_period") or 0) > 0
            and actual.get("cpu_quota") == budget["cpus"] * actual["cpu_period"])


def validate_measurement(folder, case, job, budget, row):
    if (any(row.get(key) != value for key, value in job.items()) or row["history_sha256"] != case["sha256"]
            or row["status"] not in STATUSES
            or row["limits_verified"] != verify_limits(row["limits"], budget)):
        raise ValueError(f"Measurement identity or limits mismatch: {job['id']}")
    if row["status"] in VERDICTS:
        if row["result_path"] != "run_check/run.json":
            raise ValueError(f"Missing Java archive reference: {job['id']}")
        path = folder / row["result_path"]
        record = load(path)
        row.update(started_at=record.get("started_at"), ended_at=record.get("ended_at"))
        checks = record["checker_results"]
        if "parsed_sha256" in row:
            check = verify_checker(record, job)
            if row["parsed_sha256"] != check["history_sha256"]:
                raise ValueError(f"Parsed history mismatch: {job['id']}")
        if (record["history_source_sha256"] != case["sha256"]
                or sha256(path.with_name("history_source.txt")) != case["sha256"]
                or len(checks) != 1 or checks[0]["checker"] != job["checker"]
                or checks[0]["status"] != row["status"] or checks[0]["duration_ms"] != row["checker_ms"]
                or checks[0]["stages_ms"] != row["stages_ms"]):
            raise ValueError(f"Java archive mismatch: {job['id']}")


def save_csv(path, columns, rows):
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=columns, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def table_stats(group, field):
    values = sorted(row[field] for row in group if row.get(field) is not None)
    # Nearest rank, ceil(0.95 * n), converted to a zero-based index.
    rank = (95 * len(values) - 1) // 100
    return {f"{field}_median": statistics.median(values) if values else None,
            f"{field}_min": values[0] if values else None,
            f"{field}_max": values[-1] if values else None,
            f"{field}_p95": values[rank] if values else None,
            f"{field}_count": len(values)}


def verify_inputs(config, root, *, frozen):
    """Verify the source or staged copy against the delivery configuration."""
    if "input_sha256" not in config:
        return
    pins = config["input_sha256"]
    if not isinstance(pins, dict) or set(pins) != {case["id"] for case in config["cases"]}:
        raise ValueError("Input hashes must cover exactly the configured cases")
    for case in config["cases"]:
        name = case["id"]
        files = {"history": f"inputs/{name}.txt"} if config["schema_version"] == 1 else {
            key: f"plans/{name}/{key}.json" for key in CAPTURE_INPUTS if key in case}
        if not isinstance(pins[name], dict) or set(pins[name]) != set(files):
            raise ValueError(f"Invalid input hashes for {name}")
        for key, relative in files.items():
            if sha256(root / (relative if frozen else case[key])) != pins[name][key]:
                raise ValueError(f"Changed delivery input: {name}/{key}")


def verify_evidence(archive, case):
    name = case["id"]
    evidence = case["evidence"]
    for path, digest in evidence.items():
        if sha256(archive / path) != digest:
            raise ValueError(f"Changed capture evidence: {path}")
    if case.get("capture_error"):
        return
    if (archive / "captures" / name / "incomplete").exists():
        raise ValueError(f"Incomplete capture: {name}")
    summary = load(archive / "captures" / name / "capture.json")
    if (summary["status"] != "complete" or summary["requested_isolation"] != case["db_isolation"]
            or summary["committed"] != case["transactions"] or summary["plan_sha256"] != case["plan_sha256"]
            or evidence[f"plans/{name}/plan.json"] != case["plan_sha256"]
            or evidence[f"captures/{name}/history.txt"] != case["sha256"]
            or summary["history_sha256"] != case["sha256"]):
        raise ValueError(f"Capture summary mismatch: {name}")
    if case["expected"] != "unknown":
        # Each controlled witness defines its own read slots, possibly across sessions.
        from capture import controlled_reads, inspect_capture
        from directed import GENERATORS
        plan = archive / "plans" / name
        observed = archive / "captures" / name
        document = load(plan / "plan.json")
        if document.get("generator") in GENERATORS:
            reads = inspect_capture(dict(case, schedule="schedule.json"), plan, observed)["reads"]
        else:
            events = [json.loads(line) for line in (observed / "trace.jsonl").read_text(encoding="utf-8").splitlines()]
            reads = controlled_reads(events, observed / "history.txt", case["db_isolation"],
                                     document["sessions"], load(plan / "schedule.json"))
        if reads != case.get("reads"):
            raise ValueError(f"Capture read mismatch: {name}")


def verify_experiment(archive, manifest):
    path = archive / "experiment.yaml"
    if sha256(path) != manifest["config_sha256"]:
        raise ValueError("Experiment configuration changed")
    config = yaml.safe_load(path.read_text(encoding="utf-8"))
    verify_inputs(config, archive, frozen=True)
    check_group(config["checkers"], capture=config["schema_version"] == 2)
    seed = manifest.get("viper_hash_seed")
    if viper_hash_seed(config) != seed or (seed is not None and type(seed) is not int):
        raise ValueError("Experiment Viper hash seed changed")
    if config["schema_version"] != manifest["schema_version"] or config["budget"] != manifest["budget"]:
        raise ValueError("Experiment schema or budget changed")
    for source, case in zip(config["cases"], manifest["cases"], strict=True):
        if any(case.get(k) != source.get(k) for k in ("id", "expected", "db_isolation")):
            raise ValueError("Case identity changed")
        if config["schema_version"] == 2:
            verify_evidence(archive, case)
    expected = Counter((case["id"], checker, repeat) for case in config["cases"]
                       for checker in config["checkers"] for repeat in range(1, config["repeats"] + 1))
    if expected != Counter((job["case"], job["checker"], job["repeat"]) for job in manifest["jobs"]):
        raise ValueError("Scheduled measurements differ from the experiment configuration")


def collect(archive, manifest):
    cases = {case["id"]: case for case in manifest["cases"]}
    if "config_sha256" in manifest:
        verify_experiment(archive, manifest)
    parameters = {}
    for case in cases.values():
        if case.get("capture_error"):
            continue
        if "plan" in case:
            plan = load(archive / case["plan"])
            parameters[case["id"]] = dict(plan["parameters"], generator=plan.get("generator"))
        if sha256(archive / case["history"]) != case["sha256"]:
            raise ValueError(f"History snapshot mismatch: {case['id']}")
    rows = []
    for job in manifest["jobs"]:
        source = archive / "runs" / job["id"] / "measurement.json"
        case = cases[job["case"]]
        if source.exists() and not case.get("capture_error"):
            row = load(source)
            validate_measurement(source.parent, case, job, manifest["budget"], row)
            if "capabilities" in manifest and row["status"] in VERDICTS:
                if (manifest["capabilities"][job["checker"]] != CAPABILITIES[job["checker"]]
                        or not row.get("parsed_sha256") or not row["limits_verified"]):
                    raise ValueError(f"Unverified checker or limits: {job['id']}")
                limits = (source.parent / "limits.txt").read_text(encoding="ascii").splitlines()
                if row["limits"] != {key: int(value) for key, value in (line.split("=") for line in limits)}:
                    raise ValueError(f"Raw limits mismatch: {job['id']}")
                seed = manifest.get("viper_hash_seed") if job["checker"] == "Viper" else None
                if row["limits"].get("viper_hash_seed") != seed:
                    raise ValueError(f"Viper hash seed mismatch: {job['id']}")
                usage = (source.parent / "usage.txt").read_text(encoding="ascii").splitlines()
                raw = {key: int(value) for key, value in (line.split("=") for line in usage)}
                if (row["peak_cgroup_bytes"] != raw.get("peak_bytes")
                        or row.get("cpu_ms") != raw.get("cpu_ms") or raw.get("oom_kill", 0)):
                    raise ValueError(f"Raw cgroup usage mismatch: {job['id']}")
        else:
            row = {**job, "status": "missing", "limits_verified": False, "detail": "Measurement missing",
                   "wall_ms": None, "checker_ms": None, "peak_cgroup_bytes": None, "stages_ms": {},
                   "history_sha256": case["sha256"]}
        if case.get("capture_error"):
            row.update(status="not_scheduled", detail=case["capture_error"])
        point = parameters.get(case["id"], {})
        requested = point["sessions"] * point["transactions"] if "sessions" in point and "transactions" in point else None
        row.update(viper_hash_seed=row.get("limits", {}).get("viper_hash_seed"),
                   expected=case["expected"], transactions=case["transactions"], requested=requested,
                   generator=point.get("generator"), sessions=point.get("sessions"),
                   txns_per_session=point.get("transactions"), read_ratio=point.get("readRatio"),
                   distribution=point.get("distribution"), seed=point.get("seed"), keys=point.get("keys"), ops_per_txn=point.get("operations"),
                   db_isolation=case.get("db_isolation"), plan_sha256=case.get("plan_sha256"),
                   record=f"../runs/{job['id']}/measurement.json")
        rows.append(row)
    fingerprints = {}
    for row in rows:
        if row.get("parsed_sha256"):
            fingerprints.setdefault(row["history_sha256"], set()).add(row["parsed_sha256"])
    for row in rows:
        row["input_mismatch"] = len(fingerprints.get(row["history_sha256"], ())) > 1
    return rows


def completed(row):
    return row["status"] in VERDICTS and row["limits_verified"] and not row.get("input_mismatch")


POINT_FIELDS = ["generator", "sessions", "txns_per_session", "read_ratio", "distribution"]
OBSERVED_FIELDS = ["case", "checker", "verdict", "count", "transactions", "seed", "db_isolation",
                   "keys", "ops_per_txn", "plan_sha256", *POINT_FIELDS]
SIZE_FIELDS = ["transactions", "checker", "verdict", "generator", "db_isolation"]


def observed_summary(rows):
    groups = {}
    for row in rows:
        if row["expected"] == "unknown" and completed(row):
            groups.setdefault((row["case"], row["checker"], row["status"]), []).append(row)
    for group in groups.values():
        item = {key: group[0].get(key) for key in OBSERVED_FIELDS}
        item.update(verdict=group[0]["status"], count=len(group))
        for metric in METRICS:
            item.update(table_stats(group, metric))
        yield item


def size_summary(observed):
    groups = {}
    for item in observed:
        key = tuple(item.get(field) for field in SIZE_FIELDS)
        groups.setdefault(key, []).append(item)
    for key, group in sorted(groups.items(), key=lambda pair: tuple("" if v is None else v for v in pair[0])):
        result = dict(zip(SIZE_FIELDS, key))
        result.update(captures=len(group), checks=sum(item["count"] for item in group))
        for metric in METRICS:
            values = [{metric: item.get(metric + "_median")} for item in group]
            result.update(table_stats(values, metric))
        yield result


def summarize(rows):
    groups = {}
    for row in rows:
        groups.setdefault((row["case"], row["checker"]), []).append(row)
    summary = []
    stage_rows = []
    for (case, checker), group in groups.items():
        expected = group[0]["expected"]
        valid = [row for row in group if row["status"] == expected and completed(row)]
        counts = Counter(row["status"] for row in group)
        result = {"case": case, "checker": checker, "transactions": group[0]["transactions"], "expected": expected,
                  "outcomes": ", ".join(f"{key}={count}" for key, count in sorted(counts.items())),
                  "timeouts": counts["timeout"], "completed": sum(map(completed, group)), "eligible": len(valid), "total": len(group)}
        for metric in METRICS:
            result.update(table_stats(valid, metric))
        summary.append(result)
        for row in (filter(completed, group) if expected == "unknown" else valid):
            stages = row.get("stages_ms")
            if not stages or row["checker_ms"] is None:
                continue
            total = sum(stages.values())
            overlap = total > row["checker_ms"]
            stage_times = dict(stages)
            if not overlap:
                stage_times["Untracked"] = row["checker_ms"] - total
            for stage, duration in stage_times.items():
                stage_rows.append({"id": row["id"], "case": case, "checker": checker, "stage": stage,
                                   "ms": duration, "overlap": overlap})
    return summary, stage_rows


def save_plot(directory, filename, figure):
    figure.savefig(directory / filename, metadata={"Date": None}, bbox_inches="tight")
    plt.close(figure)


def metric_plot(directory, summary, cases, checkers, metric, scale, filename, ylabel):
    figure, axis = plt.subplots(figsize=(8, 4))
    for checker in checkers:
        groups = {row["case"]: row for row in summary if row["checker"] == checker}
        value = [groups.get(case["id"], {}).get(metric + "_median") for case in cases]
        line, = axis.plot(range(len(cases)), [v / scale if v is not None else float("nan") for v in value],
                          "o-", label=checker)
        for index, case in enumerate(cases):
            if value[index] is not None:
                row = groups[case["id"]]
                axis.errorbar(index, value[index] / scale,
                              yerr=[[(value[index] - row[metric + "_min"]) / scale],
                                    [(row[metric + "_max"] - value[index]) / scale]], fmt="none",
                              color=line.get_color(), capsize=4)
    labels = [case["id"] + (f"\n{case['transactions']} transactions" if case["transactions"] else "") for case in cases]
    axis.set_xticks(range(len(cases)), labels)
    if not any(row[metric + "_median"] is not None for row in summary):
        axis.text(0.5, 0.5, "No matched measurements", ha="center", transform=axis.transAxes)
    axis.set_ylabel(ylabel)
    axis.legend()
    axis.grid(axis="y", alpha=0.25)
    save_plot(directory, filename, figure)


def stage_plot(directory, rows):
    figure, axis = plt.subplots(figsize=(11, 4))
    by_job = {}
    for row in rows:
        if not row["overlap"]:
            by_job.setdefault(row["id"], {})[row["stage"]] = row["ms"]
    stages = sorted({stage for phases in by_job.values() for stage in phases})
    base = [0] * len(by_job)
    for stage in stages:
        durations = [phases.get(stage, 0) / 1000 for phases in by_job.values()]
        axis.bar(list(by_job), durations, bottom=base, label=stage)
        base = [left + right for left, right in zip(base, durations)]
    if stages:
        axis.legend()
        axis.tick_params(axis="x", rotation=60)
    else:
        axis.text(0.5, 0.5, "No comparable stage timings", ha="center", transform=axis.transAxes)
    axis.set_ylabel("Checker stage time (s)")
    save_plot(directory, "stages.svg", figure)


def phase_table(stages, rows):
    verdicts = {row["id"]: row["status"] for row in rows}
    groups = {}
    for stage in stages:
        key = stage["case"], stage["checker"], verdicts[stage["id"]], stage["stage"]
        groups.setdefault(key, []).append(stage)
    if not groups:
        return []
    lines = ["", "## Phase timings", "",
             "Each phase uses its own available samples. Phases may overlap. Untracked is the residual "
             "when reported phases sum to at most the checker duration.", "",
             "| Case | Checker | Verdict | Phase | Samples | Median (ms) | P95 (ms) |",
             "| --- | --- | --- | --- | ---: | ---: | ---: |"]
    for key, group in sorted(groups.items()):
        stats = table_stats(group, "ms")
        lines.append("| " + " | ".join(key) + f" | {stats['ms_count']} | {stats['ms_median']} | {stats['ms_p95']} |")
    return lines


def report(directory, manifest, rows, summary, stages):
    limits = manifest["budget"]
    all_verified = all(row["limits_verified"] for row in rows)
    known = [r for r in rows if r["expected"] != "unknown"]
    known_done = [r for r in known if completed(r)]
    correct = sum(r["status"] == r["expected"] for r in known_done)
    done = sum(map(completed, rows))
    mismatches = sorted({r["case"] for r in rows if r.get("input_mismatch")})
    verdicts = {}
    for row in rows:
        if completed(row):
            verdicts.setdefault(row["history_sha256"], set()).add(row["status"])
    divergent = sorted({r["case"] for r in rows if len(verdicts.get(r["history_sha256"], ())) > 1})
    ok = done == len(rows) and correct == len(known) and not divergent
    status = "Complete" if ok else "Incomplete or divergent"
    spec = "SER" if any(c["resolved_isolation"] == "SERIALIZABLE"
                        for c in manifest.get("capabilities", {}).values()) else "SI"
    lines = [
        f"# {spec} checker comparison", "",
        f"**{status}.** {done}/{len(rows)} measurements produced a verdict under verified limits.",
        f"Known expectations matched in {correct}/{len(known_done)} completed checks ({len(known)} scheduled)."
        if known_done else f"No completed checks with a known expectation ({len(known)} scheduled).",
        f"Unknown expectations account for {done - len(known_done)}/{len(rows) - len(known)} completed observations."
        if len(rows) > len(known) else "All inputs have known expectations.",
        f"Conflicting verdicts on the same input — {', '.join(divergent) or 'none'}.",
        f"Parsed fingerprint conflicts — {', '.join(mismatches) or 'none'}.",
        "", "## Protocol", "",
        f"- Docker image `{manifest['image_id']}`. Image revision `{manifest['image_revision']}`.",
        *([f"- Viper containers use `PYTHONHASHSEED={manifest['viper_hash_seed']}`."]
          if "viper_hash_seed" in manifest else []),
        f"- Shared budget of {limits['timeout_ms']} ms wall time, {limits['memory_mib']} MiB resident cgroup limit, "
        f"{limits['cpus']} CPU quota and zero swap. Actual caps verified for every run: {all_verified}.",
        "- Serial runs on the same Docker engine with rotating checker order between repeats.",
        "- Wall time covers Docker start through process exit, or the deadline at timeout. It includes JVM, "
        "tool startup, history loading, solving and archiving.",
        "- CPU time sums cgroup activity across processes and cores. Unavailable counters are blank.",
        "- Memory is the container cgroup peak, including child processes and charged caches. Missing peaks "
        "are blank. This metric does not isolate algorithm heap use.",
        "- Curves use matched, budget-verified runs. Points show medians and ranges. Case sizes describe "
        "these fixtures and do not isolate the effect of transaction count." if known else
        "- Scatter points show per-history medians grouped by actual verdict. Stage bars average non-overlapping "
        "runs within a history, then weight histories equally by checker, verdict and committed size.",
        "- Phase names come from each checker. The stage plot includes observed phases and a residual when "
        "the phases sum to at most the checker duration. Overlapping measurements remain in the phase CSV.",
        "", "## Verdicts", "",
        "| Case | Checker | Expected | Measured outcomes | Completed | Matched |",
        "| --- | --- | --- | --- | ---: | ---: |",
    ]
    for row in summary:
        matched = row['eligible'] if row["expected"] != "unknown" else "—"
        lines.append(f"| {row['case']} | {row['checker']} | {row['expected']} | {row['outcomes']} "
                     f"| {row['completed']}/{row['total']} | {matched} |")
    if known:
        lines += ["", "## Matched runs", "",
                  "Each cell shows median / P95. Times are in milliseconds. P95 uses nearest rank, so for "
                  "fewer than 20 samples it equals the maximum. Timeouts are counted separately. "
                  "Missing metrics are excluded individually. See summary.csv for sample counts.", "",
                  "| Case | Checker | Matched | Timeouts | Wall | Checker time | CPU | Peak MiB |",
                  "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |"]
        for row in summary:
            if row["expected"] == "unknown":
                continue
            cells = []
            for metric in ("wall_ms", "checker_ms", "cpu_ms", "peak_cgroup_bytes"):
                scale = 1024 ** 2 if metric == "peak_cgroup_bytes" else 1
                cells.append(" / ".join(f"{row[metric + suffix] / scale:.1f}" for suffix in ("_median", "_p95"))
                             if row[metric + "_count"] else "—")
            lines.append(f"| {row['case']} | {row['checker']} | {row['eligible']}/{row['total']} | "
                         f"{row['timeouts']} | " + " | ".join(cells) + " |")
    lines += phase_table(stages, rows)
    if manifest.get("schema_version") == 2:
        lines += ["", "## Capture evidence", "",
                  "| Case | JDBC isolation | Reads | History or failure |",
                  "| --- | --- | --- | --- |"]
        for case in manifest["cases"]:
            name = case["id"]
            evidence = case.get("capture_error") or f"[Frozen history](../{case['history']})"
            lines.append(f"| [{name}](../captures/{name}/) | {case['db_isolation']} | {case.get('reads', '—')} | {evidence} |")
        note = ("Repeatable read permits write skew and read committed permits non-repeatable reads. "
                "A rejection under SER alone does not establish a database defect when the database ran below serializable."
                if spec == "SER" else
                "Read committed permits the controlled change. A rejection under SI alone does not establish a database defect.")
        lines += ["", note]
    if len(rows) > len(known):
        lines += ["", "[Observations grouped by actual verdict](observed.csv) are excluded from known-case timing curves."]
    if known and len(rows) > len(known):
        lines.append("The phase table and stages.csv include verified observations by actual verdict. "
                     "The stage chart uses only matched checks with known expectations.")
    if not known:
        lines += ["", "[Per-size summary](by-size.csv) pools the capture medians by committed size, checker, verdict, generator and database isolation. "
                  "It includes all seeds and other workload parameters at each size.",
                  "", "## Execution and completion", "",
                  "Java intervals use timestamped CLI records. Missing intervals are omitted. Completion counts all planned jobs.",
                  "", "![Java intervals and completion](timeline.svg)"]
    lines += ["", "## Measurements", "", "- [Per-run verdict and resource table](measurements.csv)",
              "- [Median, P95, range and sample counts](summary.csv)", "- [Phase data](stages.csv)",
              f"- Missing peaks: {sum(row['peak_cgroup_bytes'] is None for row in rows)}. "
              f"Missing phase data: {sum(not row['stages_ms'] for row in rows)}. "
              f"Runs with overlapping phases: {len({row['id'] for row in stages if row['overlap']})}.",
              "", "![Wall time](time.svg)", "", "![Container memory](memory.svg)", "", "![Stage time](stages.svg)",
              "", "## Evidence", "", "- [Run plan and environment](../manifest.json)"]
    for row in rows:
        if row["status"] in {"missing", "not_scheduled"}:
            continue
        link = f"- [{row['id']}]({row['record']})"
        if row["status"] == "reject":
            link += f" · [rejection evidence](../runs/{row['id']}/run_check/bug_0/)"
        lines.append(link)
    (directory / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0 if ok else 1


def analyze(archive):
    matplotlib.rcParams["svg.hashsalt"] = "isovista-experiment-v1"
    manifest = load(archive / "manifest.json")
    rows = collect(archive, manifest)
    summary, stages = summarize(rows)
    directory = archive / "analysis"
    directory.mkdir(exist_ok=True)
    save_csv(directory / "measurements.csv", ["id", "case", "checker", "repeat", "transactions", "expected",
             "status", "limits_verified", "wall_ms", "checker_ms", "peak_cgroup_bytes", "cpu_ms", "history_sha256", "detail",
             "parsed_sha256", "input_mismatch", "db_isolation", "plan_sha256", "requested", "seed", "keys", "ops_per_txn",
             "started_at", "ended_at", "record", "viper_hash_seed", *POINT_FIELDS], rows)
    if any(row["expected"] == "unknown" for row in rows):
        metric_columns = [
            metric + "_" + stat for metric in METRICS
            for stat in ("median", "min", "max", "p95", "count")]
        observed = list(observed_summary(rows))
        save_csv(directory / "observed.csv", OBSERVED_FIELDS + metric_columns, observed)
    save_csv(directory / "summary.csv", list(summary[0]), summary)
    save_csv(directory / "stages.csv", ["id", "case", "checker", "stage", "ms", "overlap"], stages)
    cases = sorted((case for case in manifest["cases"] if case["expected"] != "unknown"),
                   key=lambda case: (case["transactions"] or 0, case["id"]))
    checkers = sorted({job["checker"] for job in manifest["jobs"]})
    if cases:
        metric_plot(directory, summary, cases, checkers, "wall_ms", 1000, "time.svg", "End-to-end time (s)")
        metric_plot(directory, summary, cases, checkers, "peak_cgroup_bytes", 1024 ** 2, "memory.svg", "Cgroup peak (MiB)")
        known_ids = {row["id"] for row in rows if row["expected"] != "unknown"}
        stage_plot(directory, [stage for stage in stages if stage["id"] in known_ids])
    else:
        from observations import scatter, stages_by_size, timeline
        save_csv(directory / "by-size.csv", SIZE_FIELDS + ["captures", "checks"]
                 + metric_columns, size_summary(observed))
        save_plot(directory, "time.svg", scatter(observed, [
            ("wall_ms", "End-to-end time (s)", 1000), ("checker_ms", "Checker time (s)", 1000)]))
        save_plot(directory, "memory.svg", scatter(observed, [("peak_cgroup_bytes", "Cgroup peak (MiB)", 1024 ** 2)]))
        save_plot(directory, "timeline.svg", timeline(rows, summary))
        stage_plot(directory, stages_by_size(rows, stages))
    return report(directory, manifest, rows, summary, stages)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    raise SystemExit(analyze(parser.parse_args().archive))
