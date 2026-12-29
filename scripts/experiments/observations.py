"""Plots for experiments without a reference verdict."""

from collections import defaultdict
from datetime import datetime
import statistics

import matplotlib.pyplot as plt


def series_labels(rows):
    """Keep single-environment charts compact without pooling distinct captures."""
    dimensions = [name for name in ("generator", "db_isolation")
                  if len({row.get(name) for row in rows}) > 1]
    labels = {}
    for row in rows:
        values = [(row.get(name) or "unknown").removeprefix("TRANSACTION_") for name in dimensions]
        labels[row["case"], row["checker"]] = " ".join([row["checker"], *values])
    return labels


def scatter(observed, metrics):
    labels = series_labels(observed)
    figure, axes = plt.subplots(1, len(metrics), figsize=(6 * len(metrics), 3.6), squeeze=False)
    for axis, (metric, label, scale) in zip(axes[0], metrics):
        groups = defaultdict(list)
        for item in observed:
            if item[metric + "_median"] is not None:
                groups[labels[item["case"], item["checker"]], item["verdict"]].append(item)
        for (checker, verdict), group in sorted(groups.items()):
            axis.scatter([r["transactions"] for r in group],
                         [r[metric + "_median"] / scale for r in group],
                         label=f"{checker} {verdict}", marker="o" if verdict == "accept" else "x", alpha=0.72)
        if groups:
            if len(groups) > 3:
                axis.legend(fontsize=8, loc="upper left", bbox_to_anchor=(1, 1))
            else:
                axis.legend(fontsize=8)
            axis.set_xticks(sorted({r["transactions"] for r in observed}))
        else:
            axis.text(0.5, 0.5, "No verified observations", ha="center", transform=axis.transAxes)
        axis.set_xlabel("Committed business transactions")
        axis.set_ylabel(label)
        axis.grid(axis="y", alpha=0.2)
    figure.tight_layout()
    return figure


def timeline(rows, summary):
    figure, (time, rate) = plt.subplots(2, 1, figsize=(11, 5), constrained_layout=True)
    intervals = [(r["checker"], datetime.fromisoformat(r["started_at"].replace("Z", "+00:00")),
                  datetime.fromisoformat(r["ended_at"].replace("Z", "+00:00")))
                 for r in rows if r.get("started_at") and r.get("ended_at")]
    checkers = sorted({r["checker"] for r in rows})
    if intervals:
        start = min(begin for _, begin, _ in intervals)
        for i, checker in enumerate(checkers):
            spans = [((begin-start).total_seconds(), (end-begin).total_seconds())
                     for name, begin, end in intervals if name == checker]
            time.broken_barh(spans, (i-0.33, 0.66), facecolors=f"C{i}")
    else:
        time.text(0.5, 0.5, "No recorded Java intervals", ha="center", transform=time.transAxes)
    time.set_yticks(range(len(checkers)), checkers)
    time.set_xlabel("Seconds since first recorded Java start")
    cases = list(dict.fromkeys(r["case"] for r in rows))
    width = 0.8 / len(checkers)
    for i, checker in enumerate(checkers):
        by_case = {r["case"]: r for r in summary if r["checker"] == checker}
        rate.bar([n + (i-(len(checkers)-1)/2)*width for n in range(len(cases))],
                 [100 * by_case[c]["completed"] / by_case[c]["total"] for c in cases],
                 width=width, label=checker)
    rate.set_xticks(range(len(cases)), range(1, len(cases)+1))
    rate.set_xlabel("Case number in manifest order")
    rate.set_ylabel("Completed (%)")
    rate.set_ylim(0, 105)
    rate.legend(loc="upper left", bbox_to_anchor=(1, 1))
    return figure


def stages_by_size(rows, stages):
    """Average within each capture first, then weight each capture equally."""
    labels = series_labels(rows)
    by_id = {r["id"]: r for r in rows}
    group = defaultdict(lambda: defaultdict(dict))
    for stage in stages:
        if stage["overlap"]:
            continue
        row = by_id[stage["id"]]
        key = (labels[row["case"], row["checker"]], row["status"], row["transactions"])
        group[key][row["case"]].setdefault(row["id"], {})[stage["stage"]] = stage["ms"]
    result = []
    for (checker, verdict, size), histories in sorted(group.items()):
        names = sorted({stage for runs in histories.values() for run in runs.values() for stage in run})
        for name in names:
            means = [statistics.mean(run.get(name, 0) for run in runs.values()) for runs in histories.values()]
            result.append({"id": f"{checker} {verdict} · {size} tx", "stage": name,
                           "ms": statistics.mean(means), "overlap": False})
    return result
