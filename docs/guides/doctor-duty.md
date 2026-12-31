# Reproduce write skew on a hospital shift

Two doctors each change their own status to reserve, see the other on duty and commit. A fresh read can then find an empty shift. This experiment separates the staffing rule from SI and serializability.

- [Four-database matrix](#run-from-the-repository-root) · [InnoDB](#what-changes-on-innodb) · [CLI and evidence](#cli-and-evidence)
- [CockroachDB](#cockroachdb) · [TiDB](#tidb) · [YugabyteDB](#yugabytedb) · [OceanBase](#oceanbase)
- [MongoDB](#mongodb) · [Dgraph](#dgraph) · [DB9](#db9) · [YDB](#ydb)

## Replay environment

Use fresh output directories outside the original capture. `--recheck` runs the Java checkers on frozen histories without a live database. `--report-only` audits recorded outcomes using Python alone. Keep the original complete archive for both.

The eight product scripts below the matrix share [duty_run.py](../../scripts/experiments/duty_run.py). Their `environment.json` records the entry point, selected script digests and checker image ID. On a mismatch, add `--allow-version-change` to `--recheck` only for an intentional comparison. Legacy archives with no environment record show `scripts_unknown`. They require the override only for an actual mismatch against `cli` or `checker_cli` in `images.json`. Missing metadata leaves provenance unverified.

## Source and scope

[Cahill, Röhm and Fekete, SIGMOD 2008, Example 1 and Figure 1](https://courses.cs.washington.edu/courses/cse444/10sp/544M/READING-LIST/fekete-sigmod2008.pdf#page=2) describe the transaction. Each doctor conditionally updates their row and counts colleagues still on duty. Zero causes a rollback. Otherwise the doctor attempts to commit.

IsoVista fixes shift 1 and doctors 1 and 2, optionally adding doctor 3. JDBC captures both count and IDs with a single LEFT JOIN statement. Three schedules, the spare doctor and the independent final read are experimental controls.

## Run from the repository root

Use Docker with the project submodules available and fresh output directories.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:duty-m7 .
docker pull postgres:16-alpine
docker pull mysql:9.3
docker pull mariadb:11.4
python scripts/experiments/doctor_duty_matrix.py --jobs 2 --output result/shift-matrix
python scripts/experiments/doctor_duty_matrix.py --report-only result/shift-matrix --output result/shift-rebuilt
python scripts/experiments/doctor_duty_matrix.py --recheck result/shift-matrix --output result/shift-rechecked
```

[doctor_duty_matrix.py](../../scripts/experiments/doctor_duty_matrix.py) compares matching plan hashes and JDBC levels across H2, PostgreSQL, MySQL and MariaDB. Open `report.md` for the comparison and `results.json` for full rows. `--jobs` limits parallel products (default one).

For a single product, pull only the selected database image. H2 runs inside the CLI image.

```sh
python scripts/experiments/doctor_duty.py --output result/shift-pg
python scripts/experiments/doctor_duty.py --h2 --output result/shift-h2
python scripts/experiments/doctor_duty.py --mysql --output result/shift-mysql
python scripts/experiments/doctor_duty.py --maria --output result/shift-maria
python scripts/experiments/doctor_duty.py --recheck result/shift-pg --output result/shift-recheck
python scripts/experiments/doctor_duty.py --report-only result/shift-h2 --output result/shift-report
```

[doctor_duty.py](../../scripts/experiments/doctor_duty.py) runs five plans at READ COMMITTED (RC) and REPEATABLE READ (RR), plus one SERIALIZABLE case. Database containers have no published ports. The runner checks table cleanup and stops the database before invoking the checkers.

## Interpret the observations

- **Concurrent** performs both updates and both counts before either commit.
- **Staggered** performs both updates, then A counts and commits before B counts.
- **Serial** finishes A before B updates its row.

On H2 2.2.222 and PostgreSQL 16.16, A committed in all runs. PolySI accepted all committed projections. The table shows what each count returned as a list of doctors and how PolySER classified the history. Rows apply to both products unless a product is named.

| Plan and isolation | A sees | B sees | B outcome | Final on duty | PolySER |
| --- | --- | --- | --- | --- | --- |
| [skew](../../benchmarks/doctor-duty/skew.json) RC, RR | [2] | [1] | commit | [] | reject |
| skew SERIALIZABLE, H2 | [2] | [1] | commit | [] | reject |
| skew SERIALIZABLE, PostgreSQL | [2] | [1] | commit failed with SQLSTATE 40001 | [2] | accept |
| [staggered](../../benchmarks/doctor-duty/staggered.json) RC | [2] | [] | rollback | [2] | accept |
| staggered RR | [2] | [1] | commit | [] | reject |
| [serial](../../benchmarks/doctor-duty/serial.json) RC, RR | [2] | [] | rollback | [2] | accept |
| [spare](../../benchmarks/doctor-duty/spare.json) RC, RR | [2,3] | [1,3] | commit | [3] | reject |
| [serial-spare](../../benchmarks/doctor-duty/serial-spare.json) RC, RR | [2,3] | [3] | commit | [3] | accept |

**Coverage** means at least one doctor remains on duty. Both spare plans leave doctor 3. In the concurrent case each writer saw the other on duty. Neither could have run second in a serial order. The script enumerates both orders of the committed transactions and compares full rosters.

**Snapshot isolation** allows overlapping snapshots and disjoint writes here. The two opposing read-write dependencies prevent **serializability**. These observations are specific to the tested versions, settings and schedules.

## What changes on InnoDB

MySQL 9.3.0 (Connector/J 8.0.33) and MariaDB 11.4.14 (Connector/J 3.3.3) agreed with the table above except for these two cases.

| Case | Observed behavior | Committed history |
| --- | --- | --- |
| Staggered RR | B updates before A commits but issues its first ordinary query afterwards. B sees nobody, rolls back and leaves doctor 2 on duty. | Both solvers accept |
| Concurrent SERIALIZABLE | After the two updates, the collectors issue both counts concurrently. One statement fails with a deadlock. Its transaction rolls back and the other commits. | Both solvers accept |

The staggered case separates B’s first update from its first consistent read. Under SERIALIZABLE, ordinary reads can lock rows ([MySQL](https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html), [MariaDB](https://mariadb.com/docs/server/reference/sql-statements/administrative-sql-statements/set-commands/set-transaction)). Waiting for A's count before sending B's would block progress. The collector instead uses a barrier and records `count_intervals_ns` and completion order. H2 and PostgreSQL retain sequential calls.

Either actor can lose. A dash indicates a failed query, `[]` an empty result. A recognized deadlock requires SQLSTATE `40001` **and** vendor code `1213`. A lock timeout (`1205`) leaves the capture incomplete. Compare outcomes and final rosters as well as hashes.

For a dedicated instance use `db.type=MYSQL` or `MARIA` with a matching JDBC URL and create/drop access in `dbtest`. For this predicate the collector verifies InnoDB, session isolation, deadlock detection and a five-second lock wait limit. These collectors also support ordinary registers.

<a id="cockroachdb"></a>
## Trace CockroachDB retries

[cockroach_duty.py](../../scripts/experiments/cockroach_duty.py) starts three disposable in-memory nodes on an internal Docker network. All five plans run at SERIALIZABLE.

```sh
docker build -t isovista:crdb .
docker pull cockroachdb/cockroach:v25.4.2
python scripts/experiments/cockroach_duty.py --output result/shift-crdb
python scripts/experiments/cockroach_duty.py --recheck result/shift-crdb --output result/shift-crdb-recheck
python scripts/experiments/cockroach_duty.py --report-only result/shift-crdb --output result/shift-crdb-report
```

For an existing test cluster use `db.type=COCKROACHDB`, `db.isolation=TRANSACTION_SERIALIZATION` and pgJDBC. Per-session SQL gateway IDs can coincide and do not identify replica placement.

For concurrent plans A updates first. B's first transaction uses [high priority](https://www.cockroachlabs.com/docs/v25.4/transactions) to resolve the outstanding write while commits are withheld. This control can affect the victim.

- `40001` → roll back, finish the peer's planned steps and retry the entire transaction. Each actor has three attempts with 10 and 20 ms backoff. Transparent server retries remain invisible.
- [DutyAttempts](../../src/main/java/history/DutyAttempts.java) checks the v2 attempt sequence and final roster. `schedule_complete=false` can indicate a changed interleaving in a complete capture. Only confirmed commits enter `duty_versions.txt`.
- [Injected retry errors](https://www.cockroachlabs.com/docs/v25.4/transaction-retry-error-example) exercise exhaustion before the serial control. Inspect `exhausted/work/current/captures/capture-1/`. Exhaustion, cancellation, ambiguous `40003` or disconnect leave no conclusive checker input.

On v25.4.2 with pgJDBC 42.7.2, A’s commit returned `40001` in both concurrent cases. The two-doctor retry rolled back on an empty roster. In the [spare case](../../benchmarks/regression/duty-retry/history.json), A saw doctors 2 and 3, retried after B committed, saw only doctor 3 and committed.

The JDBC retry path flushes an intent to `commits.jsonl` before commit and records the outcome before the trace event. Treat an unmatched intent as unresolved. Older v2 archives can lack the journal.

<a id="tidb"></a>
## Compare TiDB transaction modes

[tidb_duty.py](../../scripts/experiments/tidb_duty.py) requires one PD, three live TiKV stores and one TiDB server on an isolated network. It runs five plans in each mode.

```sh
docker build -t isovista:tidb .
docker pull pingcap/pd:v8.5.3
docker pull pingcap/tikv:v8.5.3
docker pull pingcap/tidb:v8.5.3
docker pull mysql:9.3
python scripts/experiments/tidb_duty.py --output result/shift-tidb
python scripts/experiments/tidb_duty.py --recheck result/shift-tidb --output result/shift-tidb-check
python scripts/experiments/tidb_duty.py --report-only result/shift-tidb --output result/shift-tidb-report
```

For a dedicated instance use a MySQL JDBC URL, `db.type=TIDB-OPTIMISTIC` or `TIDB-PESSIMISTIC`, and `db.isolation=TRANSACTION_REPEATABLE_READ`. The collector verifies [transaction mode](https://docs.pingcap.com/tidb/stable/pessimistic-transaction/), isolation and `tidb_retry_limit=0` for both sessions. There are no application retries.

The separate MySQL client control targets one row. Optimistic mode lets B commit and returns 9007 on A's COMMIT. Pessimistic mode returns 1205 on B's UPDATE after a two-second wait. A then commits. The control checks the surviving value and a subsequent successful update.

On TiDB v8.5.3 with Connector/J 8.0.33 the five histories matched across modes. PolySI accepted all ten. PolySER rejected skew, spare and staggered in each mode. In staggered B saw doctor 1 on duty after A committed.

<a id="yugabytedb"></a>
## Verify YSQL isolation on YugabyteDB

[yugabyte_duty.py](../../scripts/experiments/yugabyte_duty.py) starts two successive isolated single-node YSQL instances.

```sh
docker build -t isovista:yb .
docker pull yugabytedb/yugabyte:2025.1.0.0-b168
python scripts/experiments/yugabyte_duty.py --output result/shift-yb
python scripts/experiments/yugabyte_duty.py --recheck result/shift-yb --output result/shift-yb-check
python scripts/experiments/yugabyte_duty.py --report-only result/shift-yb --output result/shift-yb-report
```

For a dedicated deployment use `db.type=YUGABYTEDB` with pgJDBC and RC or RR.

1. With `yb_enable_read_committed_isolation=false`, [RC fallback](https://docs.yugabyte.com/stable/architecture/transactions/isolation-levels/) can leave a misleading session setting. A mismatch with `yb_get_effective_transaction_isolation_level()` after UPDATE stops the capture under `fallback/`.
2. With the flag enabled, a separate RR control expects SQLSTATE 40001 on A's stale overwrite, verifies B's committed 2 and checks a new write of 3.
3. The [retry loop](../../src/main/java/collector/RetryingDuty.java) allows three attempts with a v2 commit journal and no priority override. In [staggered RR](../../benchmarks/regression/duty-read-retry/history.json), B's first count failed with 40001. The retry saw nobody and rolled back. Check the failure location and `schedule_complete` before comparing runs.

<a id="oceanbase"></a>
## Compare isolation levels on OceanBase CE

[oceanbase_duty.py](../../scripts/experiments/oceanbase_duty.py) starts one disposable 4.4.2.1 node on an internal network. Allow 6 GiB plus Docker and Java overhead.

```sh
docker build -t isovista:ob .
docker pull oceanbase/oceanbase-ce@sha256:eaa2c3b3513fa21e4a658f197c1deb93c9d6b6eb742cfa5ef0f085f82b9cec54
python scripts/experiments/oceanbase_duty.py --output result/shift-ob
python scripts/experiments/oceanbase_duty.py --recheck result/shift-ob --output result/shift-ob-check
python scripts/experiments/oceanbase_duty.py --report-only result/shift-ob --output result/shift-ob-report
```

Use `db.type=OCEANBASE` with a MySQL JDBC URL and user tenant. The collector verifies CE version, compatibility, tenant and session isolation. It uses v1 histories without application retries.

- In `controls.json` A reads 0 and B commits 2. A's overwrite commits 1 at RC. At RR and SERIALIZABLE it fails with 6235 (SQLSTATE 25000) and leaves 2. A new write of 3 must succeed.
- In the SERIALIZABLE duty case both disjoint writers committed and left the shift empty. PolySI accepted and PolySER rejected. [OceanBase 4.4.2](https://docs.oceanbase.com/oceanbase-database/V4.4.2-transaction-isolation-level-mysql-compatible-mode) documents snapshot semantics for this setting.

<a id="mongodb"></a>
## Run native MongoDB transactions through a primary election

[mongo_duty.py](../../scripts/experiments/mongo_duty.py) runs three MongoDB 8.0.12 members with 1 GiB each on an internal network. Collection uses mongosh. Stepdown targets only this disposable replica set.

```sh
docker build -t isovista:mongo .
docker pull mongo:8.0.12
python scripts/experiments/mongo_duty.py --output result/shift-mongo
python scripts/experiments/mongo_duty.py --recheck result/shift-mongo --output result/shift-mongo-check
python scripts/experiments/mongo_duty.py --report-only result/shift-mongo --output result/shift-mongo-report
```

1. The [election probe](../../scripts/experiments/mongo/replica.js) requests primary stepdown after writing 1 and before commit. Expect code 251 on the next update. The new primary must show 0 and accept 3. Uncertain commits remain untested.
2. The [same-document probe](../../scripts/experiments/mongo/conflict.js) expects conflict 112 and a transient label after a stale update. A fresh transaction reads 2 and commits 3. See `controls/results.json`.
3. The [five plans](../../scripts/experiments/mongo/capture.js) use two sessions on the new primary with [snapshot reads and majority commits](https://www.mongodb.com/docs/manual/reference/read-concern-snapshot/). `$currentOp` checks overlap. Unexpected errors stop capture without application retries.
4. Inspect `command.js`, `console.log`, `trace.json`, `capture.json` and `history.json` for returned IDs, rollbacks and final majority reads.

<a id="dgraph"></a>
## Check Dgraph writes and transaction timestamps

[dgraph_duty.py](../../scripts/experiments/dgraph_duty.py) starts one Zero and three voting Alphas in a single group on an internal network. The IsoVista image provides a Python HTTP bridge and offline Java checks.

```sh
docker build -t isovista:dgraph .
docker pull dgraph/dgraph:v24.1.4
python scripts/experiments/dgraph_duty.py --output result/shift-dg
python scripts/experiments/dgraph_duty.py --recheck result/shift-dg --output result/shift-dg-check
python scripts/experiments/dgraph_duty.py --report-only result/shift-dg --output result/shift-dg-report
```

- **Replica outage.** In `outage.json`, the runner stops a follower and commits 77. After restart, all three endpoints must return that UID and value at later timestamps. Endpoint reads cannot identify the internal serving machine.
- **Conflict.** In `control/trace.json` both actors update the same UID and predicate. A commits 1. Only an explicit abort permits B to retry, read 1 and commit 3. Missing timestamps or transport failures stop execution.
- **Duty histories.** The [workload](../../scripts/experiments/dgraph_workload.py) updates distinct UIDs, reads back writes and queries the full roster in each transaction. The [HTTP client](../../scripts/experiments/dgraph_tx.py) submits accumulated [DQL conflict keys and predicates](https://docs.dgraph.io/clients/raw-http/). An empty roster triggers a deliberate discard.
- **Offline audit.** Replay checks the plan, `http.jsonl` requests and responses, timestamped `trace.json`, v1 history and hashes.

### Test a leader crash and a lost commit response

Use the same images and a fresh directory. The two offline modes detect the group count from the capture. Older single-group captures remain readable.

```sh
python scripts/experiments/dgraph_duty.py --multi-group --output result/shift-dg2
python scripts/experiments/dgraph_duty.py --recheck result/shift-dg2 --output result/shift-dg2-check
python scripts/experiments/dgraph_duty.py --report-only result/shift-dg2 --output result/shift-dg2-report
```

The [cluster](../../scripts/experiments/dgraph_cluster.py) runs one Zero and six voting Alphas on one host. After checking [tablet assignments](https://docs.dgraph.io/v24.1/admin/dgraph-zero/) it separates the doctor and active predicates across two groups of three voters. Each plan seeds both groups atomically and updates only the active flag.

The [fault experiment](../../scripts/experiments/dgraph_faults.py) runs before the five plans, on a separate UID. Inspect `outage.json` and the original `faults.jsonl` journal.

1. Kill the elected leader outside the bridge’s network namespace, confirm a new leader and commit **77 and false** across groups during the outage. All six endpoints must agree after restart with unchanged membership and assignments.
2. A TCP relay receives the upstream response to **88 and true**, then drops the client reply. The client records `RemoteDisconnected` and `unknown` without retry or discard. Audit the relay receipt, a fresh read, a new write of **99 and false** and cleanup.
3. Offline replay checks the election, groups, timestamps, requests and values locally.

This single-host control covers reply loss after commit. Cross-host partitions, Zero failure and pre-commit cuts remain unverified. The imported Dgraph history is separate.

<a id="db9"></a>
## Run DB9 on a disposable cloud database

[db9_duty.py](../../scripts/experiments/db9_duty.py) checks the [DB9](https://db9.ai/docs/architecture/) server version on each PostgreSQL-wire session. Use your own disposable test instance with table create/drop privileges. The script does not provision an instance.

For `--live` only, install the driver in a virtual environment and supply `ISOVISTA_DB9_USER` (with tenant prefix) and `ISOVISTA_DB9_PASSWORD` via the environment. The [TLS endpoint](https://db9.ai/docs/connect/) is `pg.db9.io:5433/postgres`.

```sh
docker build -t isovista:duty .
python -m pip install 'psycopg[binary]==3.3.10' 'certifi==2026.7.22'
python scripts/experiments/db9_duty.py --live --output result/shift-db9
python scripts/experiments/db9_duty.py --recheck result/shift-db9 --output result/shift-db9-check
python scripts/experiments/db9_duty.py --report-only result/shift-db9 --output result/shift-db9-report
```

- **Isolation.** The [control](https://db9.ai/docs/sql/transactions/) requests SERIALIZABLE and checks warning 01000 and effective RR. The ten duty histories run at RC and RR.
- **Conflict.** A reads 0. B commits 2. A updates and sees 1, then COMMIT fails with 40001. A fresh transaction reads 2 and commits 3.
- **Evidence.** [duty_journal.py](../../scripts/experiments/duty_journal.py) records timed calls in `calls.jsonl`, flushing commit intent before dispatch. Inspect `controls.json` and `capture.json`. Both offline modes replay without cloud credentials or driver.
- **Recovery.** After interrupted DDL check `cleanup.json`. A lost CREATE acknowledgement leaves ownership unresolved and skips DROP. Verify the original database before retrying.

With db9-server 0.1.0 (ed96ba8), staggered B rolled back on an empty roster at RC but saw doctor 1 and committed at RR. This does not establish an RR violation or cover cloud failover.

<a id="ydb"></a>
## Check native YDB retries

[ydb_duty.py](../../scripts/experiments/ydb_duty.py) starts a [local YDB](https://ydb.tech/docs/en/quickstart) 26.2.1.14 container pinned by digest. Allow 3 GiB and a Docker-assigned loopback port.

```sh
docker build -t isovista:duty .
python -m pip install 'ydb==3.39.1'
python scripts/experiments/ydb_duty.py --live --output result/shift-ydb
python scripts/experiments/ydb_duty.py --recheck result/shift-ydb --output result/shift-ydb-check
python scripts/experiments/ydb_duty.py --report-only result/shift-ydb --output result/shift-ydb-report
```

Three Query Service sessions share a private table. The [client](../../scripts/experiments/ydb_session.py) fingerprints each session and explicit transaction. Check `calls.jsonl` and `controls.json`. This build rejected SnapshotReadWrite at BEGIN (400010). Under SerializableReadWrite a stale update aborted after B committed 2. The retry read 2 and committed 3.

For skew, spare and staggered, B’s first commit returned [ABORTED](https://ydb.tech/docs/en/reference/ydb-sdk/ydb-status-codes) (400040) with issue 2001. Only this response permits a full retry. Missing acknowledgement, UNDETERMINED (400170) or a schedule deviation stops collection. The [v2 example](../../benchmarks/regression/duty-ydb-retry/history.json) records the native code without SQLSTATE.

Check `failures` and `schedule_complete`. B's retry rolled back in the two-doctor cases and committed with doctor 3 still on duty for spare. Serial controls needed no retries. Offline replay needs no SDK. Distributed failover remains unverified.

## CLI and evidence

Use JDK 25 with Maven and the native solver available.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/doctor-duty/skew.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/doctor-duty/skew.json benchmarks/doctor-duty/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/doctor-duty/offline.properties
java --enable-native-access=ALL-UNNAMED -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict benchmarks/regression --only duty-
```

For a dedicated JDBC test instance, copy the [H2 settings](../../benchmarks/doctor-duty/h2.properties), choose the product configuration above and grant private table creation and cleanup. [DutyCollector](../../src/main/java/collector/DutyCollector.java) requires an explicit [duty plan](../../src/main/java/generator/literature/DutyPlan.java) and tracing. `TRANSACTION_SERIALIZATION` maps to JDBC 8. Add `--collect-only` to defer checks. In a private [offline config](../../benchmarks/doctor-duty/offline.properties) set `history.path` to the captured `history.json`.

1. For JDBC inspect `capture.json`, [history](../../src/main/java/history/DutyHistory.java) and `trace.jsonl`. Distinguish business rollback, serialization failure and deadlock. CockroachDB, YugabyteDB and YDB use v2 retry evidence.
2. Compare initial and final rosters, both reads, outcomes and `covered` in `duty_diff.json`. Incomplete or ambiguous observations cannot establish a verdict.
3. [DutyProjection](../../src/main/java/checker/PolySI/DutyProjection.java) assigns one register per doctor. Only confirmed commits enter `duty_versions.txt`. Conditional updates read version 0 and write 1. The fixed initial roster and complete counts determine peer versions. On rejection inspect `bug_0/conflict.dot` for opposing RW edges.

Fixed controls include [empty shift](../../benchmarks/regression/duty-skew/history.json), [spare doctor](../../benchmarks/regression/duty-spare/history.json), [serial rollback](../../benchmarks/regression/duty-serial/history.json), [two serial commits](../../benchmarks/regression/duty-serial-spare/history.json), [serialization failure](../../benchmarks/regression/duty-abort/history.json) and [deadlock](../../benchmarks/regression/duty-deadlock/history.json).
