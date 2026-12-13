# Reproduce a YCSB scan whose last row is displaced

The [YCSB scan API](https://github.com/brianfrankcooper/YCSB/blob/master/core/src/main/java/site/ycsb/DB.java) takes a starting key and a record count. The [default JDBC binding](https://github.com/brianfrankcooper/YCSB/blob/master/jdbc/src/main/java/site/ycsb/db/flavors/DefaultDBFlavor.java) includes the starting key, orders by primary key and limits the result. IsoVista repeats this operation inside transaction A. Between the two reads, transaction B inserts one fresh key and commits. This is a controlled snapshot isolation (SI) experiment over a single table. The repeated reads, schedule and extra key observations are instrumentation. The experiment covers a subset of YCSB and makes no throughput claim.

## Run the experiment

From the repository root, use a local Docker engine, the project submodules and new output directories.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:scan .
docker pull postgres:16-alpine
python scripts/experiments/ycsb_scan.py --output result/scan
python scripts/experiments/ycsb_scan.py --recheck result/scan --output result/scan-rechecked
python scripts/experiments/ycsb_scan.py --report-only result/scan --output result/scan-report
```

The first command that runs [the script](../../scripts/experiments/ycsb_scan.py) starts an isolated temporary PostgreSQL database, collects ten histories, checks table cleanup and stops the database before checking SI. The second rechecks the captures without PostgreSQL. The last reads the full archive using Python alone. Open `report.md` and follow each case link to `scan_diff.json`. The script compares the two checkers with fixed expected rows for each plan and verifies hashes, trace, schedule, isolation, counts and differences. Both checkers share a JVM. Use these results for correctness comparisons only.

## Read the windows

The initial keys are user1, user10, user20, user30 and user40. The table below omits the common `user` prefix. Each scan returns at most three rows. The last two columns describe READ COMMITTED (RC). Under REPEATABLE READ (RR) both databases retained the first window in all five cases, and both SI checks accepted.

| Plan | Start | Insert | First | Second at RC | SI at RC |
| --- | --- | --- | --- | --- | --- |
| [shift](../../benchmarks/ycsb-scan/shift.json) | 10 | 15 | 10, 20, 30 | 10, 15, 20 | reject |
| [start](../../benchmarks/ycsb-scan/start.json) | 2 | 2 | 20, 30, 40 | 2, 20, 30 | reject |
| [beyond](../../benchmarks/ycsb-scan/beyond.json) | 10 | 35 | 10, 20, 30 | 10, 20, 30 | accept |
| [below](../../benchmarks/ycsb-scan/below.json) | 10 | 0 | 10, 20, 30 | 10, 20, 30 | accept |
| [grow](../../benchmarks/ycsb-scan/grow.json) | 30 | 35 | 30, 40 | 30, 35, 40 | reject |

In *shift*, user30 still exists. Seeing user15 pushes it past the limit. In *start*, the starting key initially does not exist. String order places user10 before user2, so the first qualifying key is user20. In *grow*, space remains for a new row and no row leaves the result. An SI rejection at RC is expected when the two reads see different windows. A stable result alone cannot establish the database's isolation level.

## Run a single plan

Use JDK 11 with Maven and the native dependencies for PolySI.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/ycsb-scan/shift.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/ycsb-scan/shift.json benchmarks/ycsb-scan/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/ycsb-scan/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only scan-
```

Add `--collect-only` to the execution command for capture alone. Use `--sha256 HASH` to pin the plan. The [offline configuration](../../benchmarks/ycsb-scan/offline.properties) checks the [shift fixture](../../benchmarks/regression/scan-shift/history.json). Set `history.path` in a copy to check a different `captures/capture-1/history.json`. The [stable fixture](../../benchmarks/regression/scan-stable/history.json) retains the original window. This CLI format is separate from [YCSB point operations](workload-defaults.md#ycsb-point-operations).

## Evidence and limitations

- The [plan](../../src/main/java/generator/ycsb/ScanPlan.java) uses `ycsb-scan/v1`, strictly increasing unique initial keys, an insert and a query. Keys match `user[0-9]{1,20}`. Each row has one signed BIGINT `field0`. The query specifies `startKey`, positive 32-bit `recordCount` and `order=key_asc`. PostgreSQL uses C collation and H2 uses its default ordering. No other writers, updates, deletes, field selection or custom collations are modeled.
- The [collector](../../src/main/java/collector/ScanCollector.java) checks the full preload, executes `WHERE ycsb_key >= ? ORDER BY ycsb_key ASC LIMIT ?` twice and records rows in JDBC order. The fixed schedule requires tracing and H2 or POSTGRES-SAVE at RC or RR. Inspect `capture.json` for SQL and isolation, `trace.jsonl` for observed steps and `history.json` for the six ordered events including both commit confirmations.
- [ScanSnapshot](../../src/main/java/checker/ScanSnapshot.java) compares each ordered list of keys and values against the initial prefix. It rejects complete but incorrect results even if the two reads match each other. Missing observations, mismatched counts, different predicates or an unconfirmed write or commit cause both adapters to skip. Invalid JSON or an unsupported format fails import.
- [The diff](../../src/main/java/history/ScanHistory.java) includes both actual windows, the initial prefix and the recomputed prefix after insertion. Only an exact transition between distinct prefixes can produce `displaced`. The `removed` list describes an observed difference and does not imply a DELETE.
- [PolySI](../../src/main/java/checker/PolySI/ScanProjection.java) checks dependencies on a synthetic register representing the ordered window. It requires the first prefix to match the preload and the second to match either possible state. Other complete results skip projection. In `scan_versions.txt`, key 1 represents the window with versions 0 and 1. An insert that leaves the prefix unchanged writes only disjoint key 2. Transactions 0, 1 and 2 are initialization, A and B. The original trace establishes the schedule. A conflict graph refers to these logical keys. PolySI relies on the same window reconstruction and does not independently evaluate SQL.
