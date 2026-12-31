# Reproduce a YCSB scan whose last row is displaced

The [YCSB scan API](https://github.com/brianfrankcooper/YCSB/blob/master/core/src/main/java/site/ycsb/DB.java) takes a starting key and a record count. The [JDBC binding](https://github.com/brianfrankcooper/YCSB/blob/master/jdbc/src/main/java/site/ycsb/db/flavors/DefaultDBFlavor.java) includes that key, sorts by primary key and limits the result. IsoVista repeats the scan in one transaction to check snapshot isolation (SI).

| Plan | Concurrent changes |
| --- | --- |
| [v1](#read-the-windows) | One fresh insert |
| [v2](#two-overlapping-writers) | Two inserts and a field filter |
| [v3](#update-and-delete) | Update and delete on distinct keys |
| [v4](#same-key-retry-history) | Lock timeout, rollback and retry on the same key |
| [v5](#three-writers-and-repeated-rollbacks) | Third writer and repeated rollbacks |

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

[The v1 script](../../scripts/experiments/ycsb_scan.py) collects ten PostgreSQL histories, checks cleanup, stops the database and checks the frozen inputs. Use `--recheck` for a new checker run or `--report-only` to rebuild in Python. Follow `report.md` to `scan_diff.json`. The shared [predicate runner](../../scripts/experiments/predicate.py) sets a positive timeout, so eligible PolySI projections run in a worker JVM. Compare verdicts here. Use the [register matrix](run-si-experiment.md) for timing studies.

## Read the windows

The initial keys are user1, user10, user20, user30 and user40. The table below omits the common `user` prefix. Each scan returns at most three rows. The last two columns describe READ COMMITTED (RC). At REPEATABLE READ (RR) the expected PostgreSQL window stays unchanged and both SI checks accept. Use [the CLI](#run-a-single-plan) for individual H2 runs.

| Plan | Start | Insert | First | Second at RC | SI at RC |
| --- | --- | --- | --- | --- | --- |
| [shift](../../benchmarks/ycsb-scan/shift.json) | 10 | 15 | 10, 20, 30 | 10, 15, 20 | reject |
| [start](../../benchmarks/ycsb-scan/start.json) | 2 | 2 | 20, 30, 40 | 2, 20, 30 | reject |
| [beyond](../../benchmarks/ycsb-scan/beyond.json) | 10 | 35 | 10, 20, 30 | 10, 20, 30 | accept |
| [below](../../benchmarks/ycsb-scan/below.json) | 10 | 0 | 10, 20, 30 | 10, 20, 30 | accept |
| [grow](../../benchmarks/ycsb-scan/grow.json) | 30 | 35 | 30, 40 | 30, 35, 40 | reject |

In *shift*, user30 still exists. Seeing user15 pushes it past the limit. In *start*, the starting key initially does not exist. String order places user10 before user2, so the first qualifying key is user20. In *grow*, space remains for a new row and no row leaves the result. An SI rejection at RC is expected when the two reads see different windows. A stable result alone cannot establish the database's isolation level.

## Two overlapping writers

The [dual plan](../../benchmarks/ycsb-scan/dual.json) uses `ycsb-scan/v2` and requires an additional distinct fresh row (`secondInsert`) and a signed BIGINT lower bound (`minField0`). This controlled extension adds a filter to the YCSB-style scan. Use the image built above.

```sh
python scripts/experiments/ycsb_scan_dual.py --image isovista:scan --output result/dual-pg
python scripts/experiments/ycsb_scan_dual.py --image isovista:scan --h2 --output result/dual-h2
python scripts/experiments/ycsb_scan_dual.py --image isovista:scan --recheck result/dual-pg --output result/dual-recheck
python scripts/experiments/ycsb_scan_dual.py --report-only result/dual-pg --output result/dual-report
```

A runs `WHERE ycsb_key >= ? AND field0 >= ? ORDER BY ycsb_key ASC LIMIT ?` on a private table. B and C use separate connections. Both INSERT calls return before either writer commits. The calls are issued sequentially, with overlapping transactions. The eight events in `ycsb-scan-history/v2` must follow this order.

```text
initial → a_read_1 → b_insert → c_insert → b_commit → c_commit → a_read_2 → a_commit
```

Both reads record the same query and field bound. Both inserts must affect exactly one row. In the table below, keys omit the `user` prefix and each field value equals the numeric suffix. At RR the expected second window equals the first.

| Plan | Field minimum | B, C | First window | Second at RC | Displaced at RC |
| --- | ---: | --- | --- | --- | --- |
| dual | 10 | 15, 18 | 10, 20, 30 | 10, 15, 18 | 20, 30 |
| filtered | 20 | 15, 25 | 20, 30, 40 | 20, 25, 30 | 40 |
| hidden | 20 | 15, 18 | 20, 30, 40 | 20, 30, 40 | none |

In v2, `expected_after_insert` includes both commits. The diff adds `second_inserted` and `minField0`. ScanSnapshot still requires both reads to match the initial filtered window. PolySI projects only the original or fully recomputed window. A partial transition with a correct first read [fails the scan check](../../src/test/java/ScanTest.java) and skips projection. Each writer has its own synthetic register. B and C write keys 1 and 2 respectively when their rows enter the final prefix, or disjoint keys 3 and 4 when they do not. If neither enters, A reads a constant window marker. This avoids inferring visibility from filtered rows. The schedule excludes intermediate reads, updates, deletes, retries and same-key conflicts.

## Update and delete

The [v3 plan](../../benchmarks/ycsb-scan/mutate-bc.json) repeats the filtered scan three times. Both writers run on separate connections and finish their SQL statements before the first commit. B changes the value of an existing row. C deletes a distinct row by key and old value. Each operation must affect one row. The collector also checks the full committed table on the setup connection before dropping it.

```text
A scans → B updates → C deletes → first writer commits → A scans
        → second writer commits → A scans → A commits
```

The plan uses `ycsb-scan/v3` with `update`, `delete`, `minField0` and `commitOrder` (`BC` or `CB`). A `ycsb-scan-history/v3` records nine events including the initial table. The ordered commit confirmations establish the actual order. Missing evidence skips verification.

```sh
python scripts/experiments/ycsb_scan_mutation.py --image isovista:scan --output result/mutation-pg
python scripts/experiments/ycsb_scan_mutation.py --image isovista:scan --h2 --output result/mutation-h2
python scripts/experiments/ycsb_scan_mutation.py --image isovista:scan --recheck result/mutation-pg --output result/mutation-recheck
python scripts/experiments/ycsb_scan_mutation.py --report-only result/mutation-pg --output result/mutation-report
```

All plans start at `user10` with a minimum value of 20 and a limit of three. Keys below omit the `user` prefix. The initial window is 20, 30, 40. At RR all three reads are expected to retain that window. At RC the two orders produce different intermediate results even though the final windows match.

| Plan | Updated key and value | Deleted key | Between commits at RC | Final at RC |
| --- | --- | --- | --- | --- |
| mutate-bc | 10 → 25 | 30 | 10, 20, 30 | 10, 20, 40 |
| mutate-cb | 10 → 25 | 30 | 20, 40 | 10, 20, 40 |
| mutate-out | 20 → 5 | 1 | 30, 40 | 30, 40 |
| mutate-hidden | 10 → 15 | 1 | 20, 30, 40 | 20, 30, 40 |

ScanSnapshot compares all three ordered key/value lists to the initial window. The v3 diff records the expected window at each commit boundary and all three observations. `matches_snapshot` checks a fixed snapshot. `matches_committed` checks the latest committed state at every read. Both may be true if all changes are invisible. A rejection against SI at RC can be expected.

PolySI matches each read to the possible committed prefixes at that point. It skips a history if any read matches none of them. Register 1 tracks B and register 2 tracks C. Version 0 precedes the change and version 1 follows it. A read contributes a register version only when all matching prefixes agree on that writer. These registers describe the scheduled window observations, not general SQL dependencies.

## Same-key retry history

The [v4 plan](../../benchmarks/ycsb-scan/retry-enter.json) uses the same three connections as v3. Here B updates the row targeted by C. The plan's `delete` row is the **old** key/value pair. The `update` row must have the same key and a different value. Only commit order `BC` is valid. A single retry is part of this controlled schedule.

```sh
python scripts/experiments/ycsb_scan_retry.py --image isovista:scan --output result/retry-pg
python scripts/experiments/ycsb_scan_retry.py --image isovista:scan --h2 --output result/retry-h2
python scripts/experiments/ycsb_scan_retry.py --image isovista:scan --recheck result/retry-pg --output result/retry-recheck
python scripts/experiments/ycsb_scan_retry.py --report-only result/retry-pg --output result/retry-report
```

The `ycsb-scan-history/v4` format records 13 events in order.

```text
initial → a_read_1 → b_update → c_delete_timeout → c_rollback
        → b_commit → a_read_2 → c_retry_read → c_stale_delete
        → c_delete → c_commit → a_read_3 → a_commit
```

C waits for the locked row with a 300 ms lock timeout. PostgreSQL must return SQLSTATE `55P03` and vendor code 0. H2 must return `HYT00` and 50200. Unexpected failures stop collection. The timeout records the attempted predicate without an affected-row count. A separate event confirms rollback. After B commits, C starts a new transaction with a point read. The old predicate must affect zero rows and the new predicate must delete exactly the row that C read. The collector checks the final table before cleanup.

The capture counts three logical transactions and four attempts. It stores the configured timeout and measured wait separately. The history retains the database-specific error codes, so cross-database hashes can differ. The [audit script](../../scripts/experiments/ycsb_scan_retry.py) checks these codes against the captured product, validates all steps and compares the shared row register with the committed operations.

| Plan | B changes | Expected effect at RC |
| --- | --- | --- |
| retry-enter | user10 from 10 to 25 | Only the middle scan sees user10. The original prefix returns after deletion. |
| retry-value | user20 from 20 to 25 | The key stays in the middle window with a new value. It disappears after deletion. |
| retry-out | user20 from 20 to 5 | The update removes the row from the window. Deleting it has no further visible effect. |
| retry-hidden | user10 from 10 to 15 | Both values fall below the field bound. All three scans agree. |

At RR all three scans should retain A's initial window. C's retry begins after B commits and must read the new value even at RR. ScanSnapshot checks all three windows after validating the retry evidence. PolySI keeps the two visibility markers from v3 and adds shared row register 3. Its versions are the initial row (0), B's update (1) and C's deletion (2). The retry reads version 1 before writing version 2. The rolled-back attempt and the zero-row delete create no write versions.

Missing rollback or commit evidence, an inconsistent retry read, or incorrect affected-row counts cause both adapters to skip imported histories. The scan diff includes the failed predicate, rollback confirmation, retry rows and stale predicate. This experiment covers a known lock timeout and a successful retry. It excludes unknown commit outcomes and arbitrary numbers of retries.

### Same-key lock control

Run `python scripts/experiments/ycsb_scan_conflict.py --image isovista:scan --output result/scan-lock` to test H2 and PostgreSQL at RC and RR in isolated containers. The standalone JDBC control sets a 300 ms lock timeout and holds an update on `user20` while C tries to delete the same row. After the expected timeout C rolls back, B commits and C starts a new transaction. The retry checks the new value, tries the stale predicate, deletes using the current value, commits and checks absence on another connection. The output contains image IDs, the source hash and one JSONL record per isolation level for each database. This control tests lock handling separately. It does not submit aborted attempts to the committed-history checkers.

## Three writers and repeated rollbacks

The [early](../../benchmarks/ycsb-scan/interleave-early.json) and [late](../../benchmarks/ycsb-scan/interleave-late.json) plans run the same statements on four JDBC connections. They change only the rollback after which D commits. The plan template is `ycsb-scan/v5`, the history format is `ycsb-scan-history/v5` and the CLI history type stays `ycsb-scan`.

1. A reads the initial window. B updates user10 and holds its lock. D inserts user15 and leaves the insert uncommitted.
2. C tries to delete user10 using its old value. After each lock timeout C rolls back. Starting with the second attempt C first reads user10 again and must see the old version while B is uncommitted.
3. After rollback number `timing.insertAfterRollback`, D commits before A's next scan. A scans after every rollback, including those before D commits.
4. After `timing.rollbackCount` confirmed rollbacks, B commits and A scans again. C starts its last attempt, reads the updated value, matches zero rows with the old predicate and deletes one row with the new predicate. C commits. A scans once more and commits.

Set `rollbackCount` from 2 through 8 and `insertAfterRollback` from 1 through that count. The insert must use a fresh key. As in v4, the update and delete target the same existing row. The successful commits follow D, B, C, A. JDBC calls follow the recorded steps, with transactions overlapping. The schedule depends on confirmed rollbacks and does not use sleeps to order commits. The experiment does not search arbitrary interleavings.

```sh
python scripts/experiments/ycsb_scan_interleave.py --image isovista:scan --output result/interleave-pg
python scripts/experiments/ycsb_scan_interleave.py --image isovista:scan --h2 --output result/interleave-h2
python scripts/experiments/ycsb_scan_interleave.py --image isovista:scan --recheck result/interleave-pg --output result/interleave-check
python scripts/experiments/ycsb_scan_interleave.py --report-only result/interleave-pg --output result/interleave-report
```

The table shows expected RC keys without the `user` prefix. The original window is 20, 30, 40. At RR, A should retain the original window throughout. The [hidden control](../../benchmarks/ycsb-scan/interleave-hidden.json) places both new values below the field bound.

| Plan | Windows after successive rollbacks at RC | After B | After C |
| --- | --- | --- | --- |
| interleave-early | 15,20,30 → 15,20,30 → 15,20,30 | 10,15,20 | 15,20,30 |
| interleave-late | 20,30,40 → 20,30,40 → 15,20,30 | 10,15,20 | 15,20,30 |
| interleave-hidden | 20,30,40 → 20,30,40 | 20,30,40 | 20,30,40 |

The capture includes per-session attempt counts and `lock_waits_ms`. The history retains the timing parameters, attempt numbers, failure codes, reads and rollback confirmations. Wait durations stay outside the history hash. The diff lists the failed deletes and A's intermediate windows in `probes`. Each probe must use the original predicate.

ScanSnapshot checks every scan against the initial window. PolySI considers only committed prefixes available by the time of each read. Register 4 marks D's insert. Registers 1–3 retain the v4 meanings. Rolled-back attempts create no committed writes. A complete read inconsistent with any available prefix is rejected by ScanSnapshot and skipped by PolySI. Missing attempts, mixed timeout codes, incorrect retry versions or an unconfirmed commit cause both checks to skip.

## Run a single plan

Use JDK 25 with Maven and the native dependencies for PolySI.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/ycsb-scan/shift.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/ycsb-scan/shift.json benchmarks/ycsb-scan/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/ycsb-scan/offline.properties
java --enable-native-access=ALL-UNNAMED -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only scan-
```

Use `--load-plan` for the digest and planned schedule summary: `sessions` and planned logical `pending_transactions` are 2 for v1, 3 for v2/v3/v4, and 4 for v5; `operations` is `unknown` (scan events are recorded in the capture); `retries` is 0 for v1/v2/v3, 1 for v4, and `rollbackCount` for v5, with `attempts` is `2` for v1, `3` for v2 and v3, `4` for v4 (one fixed retry), and `rollbackCount + 4` for v5. Use the executed capture for observed counts. Add `--collect-only` for capture alone. Use `--sha256 HASH` to pin the plan. The [offline configuration](../../benchmarks/ycsb-scan/offline.properties) checks the [shift fixture](../../benchmarks/regression/scan-shift/history.json). Set `history.path` in a copy to check a different `captures/capture-1/history.json`. The [stable fixture](../../benchmarks/regression/scan-stable/history.json) retains the original window. This CLI format is separate from [YCSB point operations](transaction-plans.md#ycsb-point-operations).

## Evidence and limitations for v1

- The [plan](../../src/main/java/generator/ycsb/ScanPlan.java) uses `ycsb-scan/v1`, strictly increasing unique initial keys, an insert and a query. Keys match `user[0-9]{1,20}`. Each row has one signed BIGINT `field0`. The query specifies `startKey`, positive 32-bit `recordCount` and `order=key_asc`. PostgreSQL uses C collation and H2 uses its default ordering. No other writers, updates, deletes, field selection or custom collations are modeled.
- The [collector](../../src/main/java/collector/ScanCollector.java) checks the full preload, executes `WHERE ycsb_key >= ? ORDER BY ycsb_key ASC LIMIT ?` twice and records rows in JDBC order. The fixed schedule requires tracing and H2 or POSTGRES-SAVE at RC or RR. Inspect `capture.json` for SQL and isolation, `trace.jsonl` for observed steps and `history.json` for the six ordered events including both commit confirmations.
- [ScanSnapshot](../../src/main/java/checker/ScanSnapshot.java) compares each ordered list of keys and values against the initial prefix. It rejects complete but incorrect results even if the two reads match each other. Missing observations, mismatched counts, different predicates or an unconfirmed write or commit cause both adapters to skip. Invalid JSON or an unsupported format fails import.
- [The diff](../../src/main/java/history/ScanHistory.java) includes both actual windows, the initial prefix and the recomputed prefix after insertion. Only an exact transition between distinct prefixes can produce `displaced`. The `removed` list describes an observed difference and does not imply a DELETE.
- [PolySI](../../src/main/java/checker/PolySI/ScanProjection.java) checks dependencies on a synthetic register representing the ordered window. It requires the first prefix to match the preload and the second to match either possible state. Other complete results skip projection. In `scan_versions.txt`, key 1 represents the window with versions 0 and 1. An insert that leaves the prefix unchanged writes only disjoint key 2. Transactions 0, 1 and 2 are initialization, A and B. The original trace establishes the schedule. A conflict graph refers to these logical keys. PolySI relies on the same window reconstruction and does not independently evaluate SQL.
