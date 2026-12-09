"""Rebuild SI comparison figures and report from saved experiment measurements."""

import argparse
import csv
import hashlib
import json
import statistics
from collections import Counter
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt

VERDICTS = {"accept", "reject"}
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
        checks = record["checker_results"]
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
    values = [row[field] for row in group if row[field] is not None]
    return {f"{field}_{key}": function(values) if values else None
            for key, function in (("median", statistics.median), ("min", min), ("max", max))}


def collect(archive, manifest):
    cases = {case["id"]: case for case in manifest["cases"]}
    for case in cases.values():
        if sha256(archive / case["history"]) != case["sha256"]:
            raise ValueError(f"History snapshot mismatch: {case['id']}")
    rows = []
    for job in manifest["jobs"]:
        source = archive / "runs" / job["id"] / "measurement.json"
        case = cases[job["case"]]
        if source.exists():
            row = load(source)
            validate_measurement(source.parent, case, job, manifest["budget"], row)
        else:
            row = {**job, "status": "missing", "limits_verified": False, "detail": "Measurement missing",
                   "wall_ms": None, "checker_ms": None, "peak_cgroup_bytes": None, "stages_ms": {},
                   "history_sha256": case["sha256"]}
        row.update(expected=case["expected"], transactions=case["transactions"],
                   record=f"../runs/{job['id']}/measurement.json")
        rows.append(row)
    return rows


def summarize(rows):
    groups = {}
    for row in rows:
        groups.setdefault((row["case"], row["checker"]), []).append(row)
    summary = []
    stage_rows = []
    for (case, checker), group in groups.items():
        expected = group[0]["expected"]
        valid = [row for row in group if row["status"] == expected and row["limits_verified"]]
        counts = Counter(row["status"] for row in group)
        result = {"case": case, "checker": checker, "transactions": group[0]["transactions"], "expected": expected,
                  "outcomes": ", ".join(f"{key}={count}" for key, count in sorted(counts.items())),
                  "eligible": len(valid), "total": len(group)}
        for metric in ("wall_ms", "checker_ms", "peak_cgroup_bytes"):
            result.update(table_stats(valid, metric))
        summary.append(result)
        for row in valid:
            stages = row["stages_ms"]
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
    axis.set_xticks(range(len(cases)), [f"{case['id']}\n{case['transactions']} transactions" for case in cases])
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


def report(directory, manifest, rows, summary, stages):
    limits = manifest["budget"]
    all_verified = all(row["limits_verified"] for row in rows)
    correct = sum(row["status"] == row["expected"] and row["limits_verified"] for row in rows)
    status = "Passed" if correct == len(rows) else "Incomplete or divergent"
    lines = [
        "# SI checker comparison", "",
        f"**{status}.** {correct}/{len(rows)} checks matched their expected verdict under verified limits.",
        "", "## Protocol", "",
        f"- Docker image `{manifest['image_id']}`. Image revision `{manifest['image_revision']}`.",
        f"- Shared budget of {limits['timeout_ms']} ms wall time, {limits['memory_mib']} MiB resident cgroup limit, "
        f"{limits['cpus']} CPU quota and zero swap. Actual caps verified for every run: {all_verified}.",
        "- Serial runs on the same Docker engine with rotating checker order between repeats.",
        "- Wall time covers Docker start through process exit, or the deadline at timeout. It includes JVM, "
        "tool startup, history loading, solving and archiving.",
        "- Memory is the container cgroup peak, including child processes and charged caches. Missing peaks "
        "are blank. This metric does not isolate algorithm heap use.",
        "- Curves use matched, budget-verified runs. Points show medians and ranges. Case sizes describe "
        "these fixtures and do not isolate the effect of transaction count.",
        "- Phase names come from each checker. The stage plot includes observed phases and a residual when "
        "the phases sum to at most the checker duration. Overlapping measurements remain in the phase CSV.",
        "", "## Verdicts", "",
        "| Case | Checker | Expected | Measured outcomes | Eligible |",
        "| --- | --- | --- | --- | ---: |",
    ]
    for row in summary:
        lines.append(f"| {row['case']} | {row['checker']} | {row['expected']} | {row['outcomes']} "
                     f"| {row['eligible']}/{row['total']} |")
    lines += ["", "## Measurements", "", "- [Per-run verdict and resource table](measurements.csv)",
              "- [Median, minimum and maximum](summary.csv)", "- [Phase data](stages.csv)",
              f"- Missing peaks: {sum(row['peak_cgroup_bytes'] is None for row in rows)}. "
              f"Missing phase data: {sum(not row['stages_ms'] for row in rows)}. "
              f"Runs with overlapping phases: {len({row['id'] for row in stages if row['overlap']})}.",
              "", "![Wall time](time.svg)", "", "![Container memory](memory.svg)", "", "![Stage time](stages.svg)",
              "", "## Evidence", "", "- [Run plan and environment](../manifest.json)"]
    lines.extend(f"- [{row['id']}]({row['record']})" for row in rows if row["status"] != "missing")
    (directory / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0 if correct == len(rows) else 1


def analyze(archive):
    matplotlib.rcParams["svg.hashsalt"] = "isovista-experiment-v1"
    manifest = load(archive / "manifest.json")
    rows = collect(archive, manifest)
    summary, stages = summarize(rows)
    directory = archive / "analysis"
    directory.mkdir(exist_ok=True)
    save_csv(directory / "measurements.csv", ["id", "case", "checker", "repeat", "transactions", "expected",
             "status", "limits_verified", "wall_ms", "checker_ms", "peak_cgroup_bytes", "history_sha256", "detail",
             "record"], rows)
    save_csv(directory / "summary.csv", list(summary[0]), summary)
    save_csv(directory / "stages.csv", ["id", "case", "checker", "stage", "ms", "overlap"], stages)
    cases = sorted(manifest["cases"], key=lambda case: (case["transactions"], case["id"]))
    checkers = sorted({job["checker"] for job in manifest["jobs"]})
    metric_plot(directory, summary, cases, checkers, "wall_ms", 1000, "time.svg", "End-to-end time (s)")
    metric_plot(directory, summary, cases, checkers, "peak_cgroup_bytes", 1024 ** 2, "memory.svg", "Cgroup peak (MiB)")
    stage_plot(directory, stages)
    return report(directory, manifest, rows, summary, stages)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    raise SystemExit(analyze(parser.parse_args().archive))
