"""Rebuild register comparison figures and report from saved experiment measurements."""

import argparse
import statistics
from collections import Counter
from pathlib import Path

from evidence import (
    METRICS, STATUSES, VERDICTS, collect, completed, load, save_csv, sha256,
    validate_measurement, verify_evidence, verify_experiment, verify_inputs, verify_limits,
)

try:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
except ImportError:
    matplotlib = None
    plt = None

POINT_FIELDS = ["generator", "sessions", "txns_per_session", "read_ratio", "distribution"]
OBSERVED_FIELDS = ["case", "checker", "verdict", "count", "transactions", "seed", "db_isolation",
                   "keys", "ops_per_txn", "plan_sha256", *POINT_FIELDS]
SIZE_FIELDS = ["transactions", "checker", "verdict", "generator", "db_isolation"]


def table_stats(group, field):
    values = sorted(row[field] for row in group if row.get(field) is not None)
    # Nearest rank, ceil(0.95 * n), converted to a zero-based index.
    rank = (95 * len(values) - 1) // 100
    return {f"{field}_median": statistics.median(values) if values else None,
            f"{field}_min": values[0] if values else None,
            f"{field}_max": values[-1] if values else None,
            f"{field}_p95": values[rank] if values else None,
            f"{field}_count": len(values)}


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


def report(directory, manifest, rows, summary, stages, with_plots=True):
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
                  "Java intervals use timestamped CLI records. Missing intervals are omitted. Completion counts all planned jobs."]
        if with_plots:
            lines += ["", "![Java intervals and completion](timeline.svg)"]
    lines += ["", "## Measurements", "", "- [Per-run verdict and resource table](measurements.csv)",
              "- [Median, P95, range and sample counts](summary.csv)", "- [Phase data](stages.csv)",
              f"- Missing peaks: {sum(row['peak_cgroup_bytes'] is None for row in rows)}. "
              f"Missing phase data: {sum(not row['stages_ms'] for row in rows)}. "
              f"Runs with overlapping phases: {len({row['id'] for row in stages if row['overlap']})}.", ""]
    if with_plots:
        lines += ["![Wall time](time.svg)", "", "![Container memory](memory.svg)", "", "![Stage time](stages.svg)", ""]
    lines += ["## Evidence", "", "- [Run plan and environment](../manifest.json)"]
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
    with_plots = plt is not None
    if with_plots:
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
    metric_columns = [
        metric + "_" + stat for metric in METRICS
        for stat in ("median", "min", "max", "p95", "count")]
    if any(row["expected"] == "unknown" for row in rows):
        observed = list(observed_summary(rows))
        save_csv(directory / "observed.csv", OBSERVED_FIELDS + metric_columns, observed)
    save_csv(directory / "summary.csv", list(summary[0]), summary)
    save_csv(directory / "stages.csv", ["id", "case", "checker", "stage", "ms", "overlap"], stages)
    cases = sorted((case for case in manifest["cases"] if case["expected"] != "unknown"),
                   key=lambda case: (case["transactions"] or 0, case["id"]))
    checkers = sorted({job["checker"] for job in manifest["jobs"]})
    if with_plots:
        if cases:
            metric_plot(directory, summary, cases, checkers, "wall_ms", 1000, "time.svg", "End-to-end time (s)")
            metric_plot(directory, summary, cases, checkers, "peak_cgroup_bytes", 1024 ** 2, "memory.svg", "Cgroup peak (MiB)")
            known_ids = {row["id"] for row in rows if row["expected"] != "unknown"}
            stage_plot(directory, [stage for stage in stages if stage["id"] in known_ids])
        else:
            from observations import scatter, stages_by_size, timeline
            if not any(row["expected"] == "unknown" for row in rows):
                observed = []
            save_csv(directory / "by-size.csv", SIZE_FIELDS + ["captures", "checks"]
                     + metric_columns, size_summary(observed))
            save_plot(directory, "time.svg", scatter(observed, [
                ("wall_ms", "End-to-end time (s)", 1000), ("checker_ms", "Checker time (s)", 1000)]))
            save_plot(directory, "memory.svg", scatter(observed, [("peak_cgroup_bytes", "Cgroup peak (MiB)", 1024 ** 2)]))
            save_plot(directory, "timeline.svg", timeline(rows, summary))
            stage_plot(directory, stages_by_size(rows, stages))
    elif not cases:
        observed = list(observed_summary(rows))
        save_csv(directory / "by-size.csv", SIZE_FIELDS + ["captures", "checks"]
                 + metric_columns, size_summary(observed))
    return report(directory, manifest, rows, summary, stages, with_plots=with_plots)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    raise SystemExit(analyze(parser.parse_args().archive))
