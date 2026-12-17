"""Compare the same doctor-duty plans across four isolated JDBC products."""

import argparse
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from doctor_duty import CASES
from predicate import docker_json, read, write_json

PRODUCTS = {"h2": "H2", "pg": "POSTGRES-SAVE", "mysql": "MYSQL", "maria": "MARIA"}


def summarize(output):
    runs = {}
    names = [f"{case}-{level}" for case, level in CASES]
    lines = ["# Doctor duty across four databases", "",
             "Each cell gives the final on-duty IDs, any unsuccessful attempt and the PolySER verdict.",
             "The product reports link to both observed rosters and list the PolySI verdict.", "",
             "| Product | Server | JDBC driver | SI rejects | SER rejects | Empty shifts |",
             "| --- | --- | --- | --- | --- | --- |"]
    for key, product in PRODUCTS.items():
        rows = read(output / key / "results.json")
        if ([r["case"] for r in rows] != names or any(r["database"] != product for r in rows)
                or len({(r["version"], r["driver"]) for r in rows}) != 1):
            raise ValueError(f"Inconsistent product or case list for {key}")
        runs[key] = rows
        si = sum(r["actual"]["PolySI"] == "reject" for r in rows)
        ser = sum(r["actual"]["PolySER"] == "reject" for r in rows)
        empty = sum(not r["covered"] for r in rows)
        lines.append(f"| [{product}]({key}/report.md) | {rows[0]['version']} | {rows[0]['driver']} | "
                     f"{si} | {ser} | {empty} |")
    lines.extend(["", "| Case | H2 | PostgreSQL | MySQL | MariaDB |", "| --- | --- | --- | --- | --- |"])
    results = []
    for i, name in enumerate(names):
        group = {k: rows[i] for k, rows in runs.items()}
        if len({(r["plan_sha256"], r["jdbc_isolation"]) for r in group.values()}) != 1:
            raise ValueError(f"Plan bytes or JDBC isolation differ for {name}")
        cells = []
        for key, row in group.items():
            attempts = [f"{k} {v}" for k, v in row["outcomes"].items() if v != "committed"]
            label = ", ".join([str(row["final_on_duty"]), *attempts, row["actual"]["PolySER"]])
            cells.append(f"[{label}]({key}/checks/{name}/run/duty_diff.json)")
        lines.append(f"| {name} | " + " | ".join(cells) + " |")
        results.append(dict(case=name, products=group))
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(r["matched"] for rows in runs.values() for r in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--image", default="isovista:duty-m7")
    parser.add_argument("--jobs", type=int, choices=(1, 2, 3, 4), default=1)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--report-only", type=Path)
    mode.add_argument("--recheck", type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]

    def run(key):
        command = [sys.executable, "-B", str(Path(__file__).with_name("doctor_duty.py")),
                   "--output", str(output / key)]
        if image:
            command.extend(["--image", image])
        if args.report_only:
            command.extend(["--report-only", str(args.report_only / key)])
        elif args.recheck:
            command.extend(["--recheck", str(args.recheck / key)])
        elif key != "pg":
            command.append("--" + key)
        with (output / f"{key}.log").open("wb") as log:
            subprocess.run(command, check=True, stdout=log, stderr=subprocess.STDOUT)
        print(f"{key} complete", flush=True)

    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        list(pool.map(run, PRODUCTS))
    return 0 if summarize(output) else 1


if __name__ == "__main__":
    raise SystemExit(main())
