# Reproduce a Stock-Level result with unchanged counts and different items

[Stock-Level in TPC-C 5.11, §2.8](https://www.tpc.org/tpc_documents_current_versions/pdf/tpc-c_v5.11.0.pdf#page=44) counts distinct items from the last 20 orders in a district whose home-warehouse stock is below a threshold. IsoVista implements this predicate over three reduced tables. It repeats the instrumented query in one transaction to test snapshot isolation (SI). Section 2.8.2.3 permits weaker consistency for Stock-Level itself. An SI rejection at READ COMMITTED here is expected. This experiment makes no TPC-C compliance or throughput claim.

## Run the PostgreSQL experiment

Use new output directories from the repository root with Docker running and the submodules present.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:stock .
docker pull postgres:16-alpine
python scripts/experiments/stock_level.py --output result/stock
python scripts/experiments/stock_level.py --recheck result/stock --output result/stock-rechecked
python scripts/experiments/stock_level.py --report-only result/stock --output result/stock-report
```

The first run uses a temporary PostgreSQL instance with no published ports, checks table cleanup and stops the database before checking the four histories. The second invocation reuses the original captures without a database. The third rebuilds the report with Python alone. The script checks the plan, trace, history hashes, JDBC isolation, both commits, candidate rows, counts and verdicts. Open `report.md` and follow a case link to see changed quantities and versions. The two checks share one JVM, so use these results for correctness only.

| Plan | Isolation | First low items | Second low items | Expected SI |
| --- | --- | --- | --- | --- |
| [swap](../../benchmarks/stock-level/swap.json) | READ COMMITTED | 11, 21 | 12, 21 | reject |
| swap | REPEATABLE READ | 11, 21 | 11, 21 | accept |
| [outside](../../benchmarks/stock-level/outside.json) | READ COMMITTED | 11, 21 | 11, 21 | accept |
| outside | REPEATABLE READ | 11, 21 | 11, 21 | accept |

## Inspect one plan with Java

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/stock-level/swap.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/stock-level/swap.json benchmarks/stock-level/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/stock-level/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only stock-
```

The [H2 example](../../benchmarks/stock-level/h2.properties) runs the swap under RC. Use `--collect-only` with `--execute-plan` to omit checking, or pin plan bytes with `--sha256 HASH`. The fixed schedule requires tracing. The [offline example](../../benchmarks/stock-level/offline.properties) checks the [swap fixture](../../benchmarks/regression/stock-swap/history.json). To check another archive, set `history.path` to its `captures/capture-1/history.json` in a copy of the configuration. The [stable fixture](../../benchmarks/regression/stock-stable/history.json) retains the initial versions after the same writer commits.

## What a plan fixes

- The `tpcc-stock-level/v1` [plan](../../src/main/java/generator/tpcc/StockLevelPlan.java) takes a positive warehouse ID with room for a second warehouse, district 1–10 and threshold 10–20. The default is (1, 2, 15). Updates specify existing stock keys in strictly increasing (warehouse, item) order, a nonnegative quantity and version 1. All inputs are signed 32-bit integers.
- The [generator](../../src/main/java/generator/tpcc/TpccGenerator.java) fixes the initial data for this template version. DISTRICT gives next order 3021. ORDER_LINE has five lines per order in [3001, 3021) and four additional rows outside the window, district or warehouse. STOCK starts at version 0. All three tables are private to the run. The collector reads back the preload before starting A and B.
- A reads the district, 100 order lines and seven distinct home-warehouse stock rows, including rows above the threshold. Item 11 is supplied remotely but counted at home. SQL returns quantity, version, the strict threshold comparison and a window count. Session B changes items 11 and 12 from 14 and 15 units to 15 and 14 in one transaction. The outside plan changes 31 and 32 instead. After B confirms commit, A repeats the reads and commits. District and order lines are immutable throughout.
- [Capture](../../src/main/java/collector/StockLevelCollector.java) records SQL and driver details in `capture.json`, the ordered logical steps in `trace.jsonl` and the complete observed preload, parameter values, read rows, aggregates, updates and commits in `history.json`. Each logical read spans three statements. No other writer can run during a read.

## Interpret the evidence

[StockSnapshot](../../src/main/java/checker/StockSnapshot.java) independently filters the observed preload in Java. Because A read before the only writer, both reads must match that initial snapshot under SI. It compares the window, order lines, stock quantities and versions as well as the qualifying items and count. The result covers the instrumented reads. A count alone cannot identify a substitution.

[PolySI](../../src/main/java/checker/PolySI/StockProjection.java) checks a narrower projection. It requires unchanged order membership, an exact first stock read, complete candidate keys, known quantity/version pairs and aggregates consistent with the stock rows. Otherwise it skips. It stores `stock_versions.txt` with key `(warehouse << 32) | item` and value equal to the version. Transactions 0, 1 and 2 represent initialization, A and B respectively. The original JSON retains quantities and item IDs. PolySI checks register dependencies after these guards and does not evaluate SQL.

Both checks skip incomplete scans, an unconfirmed preload, mismatched inputs, missing commits or unconfirmed writes. Unknown formats and malformed JSON fail loading. Complete histories produce `stock_level_diff.json`. Each rejection preserves the original JSON and the difference in `bug_N/`. PolySI can additionally emit `conflict.dot`. Other TPC-C transactions, concurrent order mutations, arbitrary SQL, additional writers and Web uploads of this format are outside this template.
