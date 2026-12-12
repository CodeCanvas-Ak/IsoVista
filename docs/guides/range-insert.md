# Check a range read across a concurrent insert

This experiment asks whether two complete reads in one transaction can come from a single snapshot. Session A reads the same closed primary-key interval twice. Between reads, session B inserts one fresh key and commits. A has no writes and the table has no other writers.

## Run the PostgreSQL matrix

From the checkout root with Docker running and the submodules present, use fresh output directories.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:range .
docker pull postgres:16-alpine
python scripts/experiments/range_insert.py --output result/range
python scripts/experiments/range_insert.py --recheck result/range --output result/range-rechecked
python scripts/experiments/range_insert.py --report-only result/range --output result/range-report
```

The first command that runs the script starts a disposable PostgreSQL 16 container with a temporary data directory, no published ports and no external network. Only the collection containers join its network namespace. Each case creates and drops its own table. The script checks cleanup, stops PostgreSQL, then runs both SI checks on each frozen JSON history in a container without networking. It exits nonzero for unexpected rows, inconclusive results or mismatches. This is a correctness test. Both implementations share a JVM and their runtime measurements are unsuitable for performance comparisons.

`--recheck` starts the checkers in Docker with no database. `--report-only` validates and rebuilds the report from a full run using Python alone. Both preserve the original archive. Inspect `report.md` for the paired result sets and `results.json` for database versions, history hashes and verdicts.

## Expected observations

The [inside](../../benchmarks/range/inside.json) and [outside](../../benchmarks/range/outside.json) plans preload IDs 5, 10, 30 and 35. The SELECT returns both id and val, uses `id BETWEEN ? AND ?` with parameters 10 and 30, and orders by id. The query has no limit, extra filters or tombstones.

| PostgreSQL isolation | Insert ID | First scan IDs | Second scan IDs | Expected SI |
| --- | --- | --- | --- | --- |
| READ COMMITTED | 20 | 10, 30 | 10, 20, 30 | reject |
| REPEATABLE READ | 20 | 10, 30 | 10, 30 | accept |
| READ COMMITTED | 40 | 10, 30 | 10, 30 | accept |
| REPEATABLE READ | 40 | 10, 30 | 10, 30 | accept |

[PostgreSQL 16 isolation semantics](https://www.postgresql.org/docs/16/transaction-iso.html) allow successive READ COMMITTED statements to see different committed data. The first rejection records the difference between RC and the requested SI specification. It is expected database behavior.

## Inspect or run one case

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/range/inside.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/range/inside.json benchmarks/range/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/range/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only range-
```

The [H2 configuration](../../benchmarks/range/h2.properties) runs RC on an in-memory database. The [offline configuration](../../benchmarks/range/offline.properties) imports a fixed phantom history. To run Java without Viper dependencies, select just `checker.isolation=RANGE_SNAPSHOT_ISOLATION`. To import a saved history, set `history.path` in a copy of the offline configuration to its `history.json`. For a live run, `--collect-only` saves the history without a verdict. Use `--sha256` to pin input plan bytes. The template fixes the schedule and requires tracing.

### Evidence and limitations

- A `range-insert/v1` plan supplies ordered unique initial rows, lower and upper bounds and one new row. IDs and values are signed 64-bit integers. The table is private to this execution. Two JDBC connections execute blocking statements in a fixed order. The SELECT result is exhausted before handing control to B, and commit must return before the next read.
- In `captures/<case>/run/captures/capture-1/`, `capture.json` records SQL, driver, isolation, outcome and hashes. `trace.jsonl` records the order and elapsed times of completed operations. `history.json` contains the initial scan, first scan, insert with affected row count, B commit, second scan and A commit. Interruption leaves an incomplete marker. A failed operation never supplies a successful observation.
- In `checks/<case>/run/`, `range_diff.json` compares (id, val) pairs with the expected snapshot and between scans. `run.json` lists actual checker outcomes. Every rejection has its own `bug_N/bug_hist.json` and row difference. These checks do not emit DOT.
- [RangeSnapshot](../../src/main/java/checker/RangeSnapshot.java) checks that both scans exactly equal the initial rows inside the interval. This follows from the confirmed order and the absence of any earlier writer. It covers only this two-transaction pattern. It cannot evaluate general SQL, updates, deletes or multiple writers.
- The [Viper adapter](../../src/main/java/history/serializer/ViperHistorySerializer.java) saves the actual inputs in `viper_range/`. J0 represents the global initial state, J1 contains both range operations in order, and J2 uses a successful write for the single confirmed fresh insert. In Viper revision `d7b694b`, ALGO 6 builds missing-key dependencies through upserts. A direct insert with a zero absence marker missed the fixed phantom. The fresh-write mapping distinguishes the [phantom](../../benchmarks/regression/range-phantom/history.json) and [stable](../../benchmarks/regression/range-stable/history.json) fixtures.
- Viper alone also accepted the [omitted initial row](../../benchmarks/regression/range-omitted/history.json) fixture. The adapter therefore requires an exact first scan and a second scan equal to the initial range with or without the one eligible inserted row. Other complete observations are checked by RangeSnapshot while Viper records `skipped`. Both skip [incomplete evidence](../../benchmarks/range/fixtures/incomplete.json), mismatched predicates or unconfirmed commits. Malformed JSON and unknown formats fail loading. An empty complete scan is valid.
