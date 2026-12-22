# Reproduce write skew on a hospital shift

Two doctors each change their own status to reserve. Both check the same shift, each sees the other doctor on duty, and both commit. A new connection sees an empty shift. How can two successful checks leave nobody on duty?

## Replay environment

The CockroachDB, TiDB, YugabyteDB, OceanBase, MongoDB, Dgraph, DB9 and YDB commands record the local Docker image ID and script hashes in `environment.json`. Use a fresh output directory outside the source archive. A recheck stops when the entry point, recorded scripts or checker image differ. For an intentional comparison, add `--allow-version-change` to `--recheck`. The output records the differences. Legacy captures without `environment.json` record `scripts_unknown`: their recorded checker image IDs are read from `images.json` (`cli`, or `checker_cli` for native-driver journal captures, never `source_cli`), and only an actual mismatch with a recorded image ID requires `--allow-version-change` (missing image metadata alone does not). A report-only run reads archived results without Docker and makes no claim about reproducing the checker environment.

## Source and scope

Cahill, Röhm and Fekete, [Serializable Isolation for Snapshot Databases, SIGMOD 2008, Example 1 and Figure 1](https://courses.cs.washington.edu/courses/cse444/10sp/544M/READING-LIST/fekete-sigmod2008.pdf#page=2), describe the constraint and transaction. Each doctor first conditionally updates their own row from on duty to reserve. The transaction counts distinct doctors still on duty for the same shift. Zero causes a rollback, otherwise it attempts to commit.

IsoVista fixes shift 1 and doctor IDs 1 and 2, with an optional third doctor. A single SQL statement returns the aggregate and its matching IDs using a LEFT JOIN. An empty set still yields a zero count. This extra evidence lets the platform verify the identities behind the count. The three schedules, third doctor, database comparison and independent final read are project controls. The experiment does not implement the paper's concurrency control algorithm.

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

The [matrix runner](../../scripts/experiments/doctor_duty_matrix.py) runs the same plans on H2, PostgreSQL, MySQL and MariaDB. It checks plan digests and JDBC levels before comparing each case. Open `report.md` for the four-way comparison or `results.json` for the full rows. `--jobs` limits parallel products and defaults to 1.

For a single product, pull only the selected database image. H2 runs inside the CLI image.

```sh
python scripts/experiments/doctor_duty.py --output result/shift-pg
python scripts/experiments/doctor_duty.py --h2 --output result/shift-h2
python scripts/experiments/doctor_duty.py --mysql --output result/shift-mysql
python scripts/experiments/doctor_duty.py --maria --output result/shift-maria
python scripts/experiments/doctor_duty.py --recheck result/shift-pg --output result/shift-recheck
python scripts/experiments/doctor_duty.py --report-only result/shift-h2 --output result/shift-report
```

The [experiment](../../scripts/experiments/doctor_duty.py) runs five plans at READ COMMITTED (RC) and REPEATABLE READ (RR), plus one SERIALIZABLE run. Each external database runs in a disposable, network-isolated container with no published ports. The CLI shares its loopback interface during capture. The runner checks for remaining tables before stopping the database. The checkers run offline. Open `report.md` for per-case links and `results.json` for versions, hashes and verdicts. Use `--recheck` to run the checkers on existing captures and `--report-only` to validate and rebuild in Python without Docker.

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

**Coverage** means the final shift has at least one doctor on duty. Compare the last two rows. Both leave doctor 3 on duty. In the concurrent run each writer saw the other still on duty, so neither could have run second in a serial execution. The script independently enumerates the orders of committed transactions and compares the full observed sets and final rows.

**Snapshot isolation** allows the two writers to read their own changes and the other's original row from overlapping snapshots. They write different keys. The two opposing read-write dependencies prevent **serializability**. These checks concern the committed history under the stated assumptions. The product comparison covers only these versions, JDBC settings, schema and interleavings.

## What changes on InnoDB

MySQL 9.3.0 (Connector/J 8.0.33) and MariaDB 11.4.14 (Connector/J 3.3.3) agreed with the table above except for these two cases.

| Case | Observed behavior | Committed history |
| --- | --- | --- |
| Staggered RR | B updates before A commits but issues its first ordinary query afterwards. B sees nobody, rolls back and leaves doctor 2 on duty. | Both solvers accept |
| Concurrent SERIALIZABLE | After the two updates, the collectors issue both counts concurrently. One statement fails with a deadlock. Its transaction rolls back and the other commits. | Both solvers accept |

The staggered case distinguishes the first update from the first consistent read. With auto-commit disabled, SERIALIZABLE turns ordinary reads into locking reads. See the [MySQL InnoDB isolation guide](https://dev.mysql.com/doc/refman/8.4/en/innodb-transaction-isolation-levels.html) and [MariaDB transaction guide](https://mariadb.com/docs/server/reference/sql-statements/administrative-sql-statements/set-commands/set-transaction). Waiting for A's locking count to finish before sending B's count would cause the client to block the experiment. In this case only, the driver uses a barrier after both updates and records both call intervals in `count_intervals_ns`. The count events appear in completion queue order. The other two products keep their original sequential calls. This comparison fixes the plan and JDBC level while allowing that scheduling difference.

Either transaction can be the deadlock victim. A failed count has no returned rows or count. The report shows a dash for that query and `[]` for a successful query with zero matches. The original event retains SQLSTATE `40001` and vendor code `1213`. A [MySQL deadlock](https://dev.mysql.com/doc/mysql-errors/8.0/en/server-error-reference.html) or [MariaDB deadlock](https://mariadb.com/docs/server/reference/error-codes/mariadb-error-codes-1200-to-1299/e1213) requires both codes here. A lock wait timeout (1205) leaves the capture incomplete even if the driver returns the same SQLSTATE. A repeat can change the victim and event order. Compare the transaction outcomes, final roster and verdicts as well as the hashes.

For an existing dedicated deployment, set `db.type=MYSQL` with `jdbc:mysql://127.0.0.1:3306/dbtest` or `db.type=MARIA` with `jdbc:mariadb://127.0.0.1:3306/dbtest` in a private copy of the [configuration](../../benchmarks/doctor-duty/h2.properties). Use credentials with access to create and drop private tables in `dbtest`. The collector verifies InnoDB and reads back each session's isolation before the transactions begin. The runner expects deadlock detection enabled and a session lock wait limit of five seconds. These two products currently support the doctor-duty SQL predicate only.

<a id="cockroachdb"></a>
## Trace CockroachDB retries

The [runner](../../scripts/experiments/cockroach_duty.py) starts three disposable in-memory nodes on one internal Docker network without published ports. It uses the same five plans at SERIALIZABLE. Run from the project root with fresh output paths.

```sh
docker build -t isovista:crdb .
docker pull cockroachdb/cockroach:v25.4.2
python scripts/experiments/cockroach_duty.py --output result/shift-crdb
python scripts/experiments/cockroach_duty.py --recheck result/shift-crdb --output result/shift-crdb-recheck
python scripts/experiments/cockroach_duty.py --report-only result/shift-crdb --output result/shift-crdb-report
```

For an existing dedicated cluster use a private copy of the [configuration](../../benchmarks/doctor-duty/h2.properties) with `db.type=COCKROACHDB`, `db.isolation=TRANSACTION_SERIALIZATION`, a pgJDBC URL and credentials. Use `--execute-plan` with a doctor-duty plan. The collector verifies the product before DDL and reads each session's server version, isolation and SQL gateway node ID. The runner enables pgJDBC host balancing. Both sessions may use the same node. Gateway IDs do not identify replica placement.

For concurrent plans only, A updates first. B then starts its first transaction with `SET TRANSACTION PRIORITY HIGH` so its count can resolve A's outstanding write while the plan holds both commits. This is a controlled conflict. Priority can affect which transaction aborts. Default-priority trials also produced query cancellations while waiting for locks. See [CockroachDB transactions and priorities](https://www.cockroachlabs.com/docs/v25.4/transactions).

* Each observed `40001` terminates that attempt. The client rolls it back, finishes the other actor's planned steps and retries the entire transaction, including the UPDATE and a fresh count. Each actor gets at most three attempts with 10 and 20 ms backoff. A zero count triggers a business rollback. The driver cannot count transparent server retries.
* In `doctor-duty-history/v2`, a failed event has an attempt number, outcome and SQLSTATE. It has no fabricated return value. `schedule_complete=false` identifies changed interleavings. A complete capture can still be checked after validating every attempt and the independent final roster. The [validator](../../src/main/java/history/DutyAttempts.java) rejects stale reads, missing updates and replay after a confirmed commit. Only the last confirmed commits enter `duty_versions.txt`.
* The runner [injects retry errors](https://www.cockroachlabs.com/docs/v25.4/transaction-retry-error-example) in separate sessions before the serial control. Inspect `exhausted/work/current/captures/capture-1/`. Exhaustion, query cancellation, ambiguous `40003` and connection failure leave the capture incomplete without checker input. The runner checks cleanup and then executes the serial control on the same cluster.

On v25.4.2 with pgJDBC 42.7.2, A's commit returned `40001` in both concurrent cases. In the two-doctor case A retried, saw an empty roster and rolled back. In the [three-doctor capture](../../benchmarks/regression/duty-retry/history.json) A first saw doctors 2 and 3, then saw only doctor 3 after B committed. Its second attempt committed. The serial and staggered controls completed on the first attempt. Inspect `results.json` for each pair of gateways, attempt counts, failure locations, hashes and verdicts.

The CLI also forces an intent record to `commits.jsonl` before calling JDBC commit and records the returned result before writing the corresponding trace event. During recovery, treat any unmatched intent as unresolved. This file is diagnostic evidence. It cannot make a database commit atomic with a filesystem write. An incomplete run is never replayed automatically. Older v2 archives lack this journal.

<a id="tidb"></a>
## Compare TiDB transaction modes

The [TiDB runner](../../scripts/experiments/tidb_duty.py) starts one PD, three TiKV stores and one TiDB server on an isolated Docker network. It checks that three stores are up before running the five plans in each mode. Run from the repository root in a fresh output directory.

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

For a dedicated deployment use the doctor-duty configuration with a MySQL JDBC URL, `db.type=TIDB-OPTIMISTIC` or `TIDB-PESSIMISTIC` and `db.isolation=TRANSACTION_REPEATABLE_READ`. Both strategies require an explicit duty plan. The collector verifies the TiDB version before creating tables, sets [the transaction mode](https://docs.pingcap.com/tidb/stable/pessimistic-transaction/) and disables transaction retries with `tidb_retry_limit=0`. It reads back both sessions' mode, retry limit and isolation. No application retries are performed.

The separate same-row control uses the MySQL command-line client. A updates one row and verifies its own write before B tries to change it. In optimistic mode B commits and A receives 9007 on COMMIT. In pessimistic mode B receives 1205 on UPDATE after a two-second lock wait and A commits. The script checks the failed session, statement line, SQLSTATE, final value and a subsequent successful update. The controls are excluded from the checker inputs.

On TiDB v8.5.3 with Connector/J 8.0.33 the five duty histories matched across modes. PolySI accepted all ten. PolySER rejected skew, spare and staggered in each mode. In staggered, B updates before A commits and still sees doctor 1 on duty on its first count afterwards. The two writers touch distinct rows, unlike the same-row control.

<a id="yugabytedb"></a>
## Verify YSQL isolation on YugabyteDB

The [runner](../../scripts/experiments/yugabyte_duty.py) starts disposable single-node YSQL instances in succession with no external network. Use fresh output paths.

```sh
docker build -t isovista:yb .
docker pull yugabytedb/yugabyte:2025.1.0.0-b168
python scripts/experiments/yugabyte_duty.py --output result/shift-yb
python scripts/experiments/yugabyte_duty.py --recheck result/shift-yb --output result/shift-yb-check
python scripts/experiments/yugabyte_duty.py --report-only result/shift-yb --output result/shift-yb-report
```

For an existing dedicated YSQL deployment use a private copy of the duty configuration with `db.type=YUGABYTEDB`, a pgJDBC URL, credentials and either `TRANSACTION_READ_COMMITTED` or `TRANSACTION_REPEATABLE_READ`. This strategy requires an explicit doctor-duty plan.

1. With `yb_enable_read_committed_isolation=false`, the [RC fallback to snapshot isolation](https://docs.yugabyte.com/stable/architecture/transactions/isolation-levels/) can leave the session reporting read committed. The collector compares that setting to `yb_get_effective_transaction_isolation_level()` inside each writer after UPDATE. A mismatch stops capture and leaves an incomplete diagnostic under `fallback/`.
2. With the flag enabled, the runner uses a separate same-key control. A reads 0 in RR, B commits 2, and A tries to overwrite the same key. The control requires SQLSTATE 40001, verifies that 2 survived and confirms a new write of 3. Only the five duty plans at both levels enter checker comparison.
3. The [shared retry loop](../../src/main/java/collector/RetryingDuty.java) uses at most three attempts and the v2 commit journal without a priority override on YSQL. In the [staggered RR example](../../benchmarks/regression/duty-read-retry/history.json), B's first count failed with 40001. Only its retry returned an empty list and triggered a business rollback. A read restart can vary between runs. Check the failure steps and `schedule_complete` before comparing final reads.

<a id="oceanbase"></a>
## Compare isolation levels on OceanBase CE

The [runner](../../scripts/experiments/oceanbase_duty.py) creates one disposable 4.4.2.1 node on an internal Docker network. Allow 6 GiB for the server plus headroom for Docker and Java. Stop other memory-intensive jobs before booting it. Use fresh output directories.

```sh
docker build -t isovista:ob .
docker pull oceanbase/oceanbase-ce@sha256:eaa2c3b3513fa21e4a658f197c1deb93c9d6b6eb742cfa5ef0f085f82b9cec54
python scripts/experiments/oceanbase_duty.py --output result/shift-ob
python scripts/experiments/oceanbase_duty.py --recheck result/shift-ob --output result/shift-ob-check
python scripts/experiments/oceanbase_duty.py --report-only result/shift-ob --output result/shift-ob-report
```

For a dedicated MySQL user tenant set `db.type=OCEANBASE` with a MySQL JDBC URL and tenant credentials in a private configuration. Use an explicit duty plan. The collector checks the CE version, compatibility mode and tenant ID before DDL, then checks both connections against that identity and reads back the isolation level. It uses the v1 history without application retries. An unexpected SQL error stops collection.

- In `controls.json`, A reads 0 and B commits 2 on the same key. A then tries to write 1. At RC the new value is 1. At RR and SERIALIZABLE the UPDATE fails with 6235 (SQLSTATE 25000) and the value remains 2. A new write of 3 must succeed in all three cases. The runner checks both schemas for leftover tables.
- In `report.md`, each doctor updates a different row. Run all five plans at RC and RR and the two-doctor concurrent plan at SERIALIZABLE. In the last case both transactions committed and left the shift empty. PolySI accepted the projected history and PolySER rejected it. [OceanBase 4.4.2](https://docs.oceanbase.com/oceanbase-database/V4.4.2-transaction-isolation-level-mysql-compatible-mode) documents snapshot isolation for this setting. PolySER tests the stronger requirement that the observed history admit a serial order.

<a id="mongodb"></a>
## Run native MongoDB transactions through a primary election

The [runner](../../scripts/experiments/mongo_duty.py) starts three MongoDB 8.0.12 members on one internal Docker network with a 1 GiB limit per member. It uses the image's mongosh for collection and the IsoVista image for offline checking. Use fresh output directories. The runner accepts no external database address and triggers stepdown only in its disposable replica set.

```sh
docker build -t isovista:mongo .
docker pull mongo:8.0.12
python scripts/experiments/mongo_duty.py --output result/shift-mongo
python scripts/experiments/mongo_duty.py --recheck result/shift-mongo --output result/shift-mongo-check
python scripts/experiments/mongo_duty.py --report-only result/shift-mongo --output result/shift-mongo-report
```

1. The [election probe](../../scripts/experiments/mongo/replica.js) writes 1 inside a transaction and requests primary stepdown before commit. The next update should fail with code 251. The new primary must still show 0 and accept 3. This tests interruption before commit. It leaves uncertain commit results untested.
2. The [same-document probe](../../scripts/experiments/mongo/conflict.js) reads 0 in A, commits 2 outside A and attempts a stale update in A. It expects write conflict 112 and a transient transaction label. A fresh transaction must read 2 and commit 3. Inspect both probes in `controls/results.json`. Neither probe enters the duty history.
3. Each [duty plan](../../scripts/experiments/mongo/capture.js) uses two independent sessions on the new primary with [snapshot reads and majority commits](https://www.mongodb.com/docs/manual/reference/read-concern-snapshot/). After each update, `$currentOp` counts active snapshot transactions. A count of two confirms overlap in the concurrent and staggered schedules. The runner records the actual sorted doctor IDs, business rollbacks and final majority read. Any unexpected error interrupts capture. No application retries are made in these five plans.
4. Inspect each plan's `command.js`, `console.log`, `trace.json`, `capture.json` and `history.json`. The Python runner cross-checks these files before passing the v1 history to the Java checkers. The report compares committed versions with the same serial-order enumeration used for SQL. Use the original capture folder as the source for both offline modes.

<a id="dgraph"></a>
## Check Dgraph writes and transaction timestamps

The [Dgraph runner](../../scripts/experiments/dgraph_duty.py) starts one Zero and three voting Alphas in a single replication group on an internal Docker network. It uses the IsoVista image for a Python HTTP bridge and for offline Java checks. Run from the repository root with fresh output directories.

```sh
docker build -t isovista:dgraph .
docker pull dgraph/dgraph:v24.1.4
python scripts/experiments/dgraph_duty.py --output result/shift-dg
python scripts/experiments/dgraph_duty.py --recheck result/shift-dg --output result/shift-dg-check
python scripts/experiments/dgraph_duty.py --report-only result/shift-dg --output result/shift-dg-report
```

- **Replica outage.** The runner creates a probe with value 0, stops a non-leader Alpha and commits 77 while it is down. After restart, all three HTTP endpoints must return the same UID and value at timestamps later than the commit. See `outage.json`. Endpoint reads do not prove which machine served a read internally.
- **Conflict and recovery.** In `control/trace.json` both transactions read 0 and stage updates to the same UID and predicate. Their conflict keys must intersect. A commits 1. Only an explicit server abort of B at commit allows the single whole-transaction retry, which must read 1 and commit 3. A transport failure or missing commit timestamp stops the run.
- **Duty histories.** Each doctor has one UID with integer `doctor` and Boolean `active` predicates. The [workload](../../scripts/experiments/dgraph_workload.py) updates different UIDs, reads back each change, then reads the complete fixed roster in each writer's transaction. An empty roster triggers a deliberate discard. The [HTTP client](../../scripts/experiments/dgraph_tx.py) follows the [DQL transaction protocol](https://docs.dgraph.io/clients/raw-http/) and submits the accumulated conflict keys and predicates. Only confirmed commits enter the checker projection.
- **Offline audit.** Each case contains the plan, raw DQL requests and responses in `http.jsonl`, timestamped events in `trace.json`, a v1 history and SHA-256 digests. Both offline modes run the client against recorded responses, compare each request and check the transaction order. Use the original capture as input. Recheck runs the Java checkers again. Report-only verifies the archived verdicts without Docker.

### Test a leader crash and a lost commit response

Use the same images and a fresh directory. The two offline modes detect the group count from the capture. Older single-group captures remain readable.

```sh
python scripts/experiments/dgraph_duty.py --multi-group --output result/shift-dg2
python scripts/experiments/dgraph_duty.py --recheck result/shift-dg2 --output result/shift-dg2-check
python scripts/experiments/dgraph_duty.py --report-only result/shift-dg2 --output result/shift-dg2-report
```

The [cluster](../../scripts/experiments/dgraph_cluster.py) runs one Zero and six voting Alphas on one host. The runner checks [Zero's membership and tablet assignments](https://docs.dgraph.io/v24.1/admin/dgraph-zero/) and moves the doctor tablet if necessary. Each group has three voters. Each plan seeds both groups in one transaction, reads both predicates, and updates only the active flag in each doctor's transaction.

The [fault experiment](../../scripts/experiments/dgraph_faults.py) runs before the five plans, on a separate UID. Inspect `outage.json` and the original `faults.jsonl` journal.

1. The runner kills the elected leader of the group outside the bridge's network namespace. It confirms the exit, waits for a different leader, and reads the seed through that leader. It commits **77 and false** across both groups while the old leader is still down. All six endpoints must return both values after restart. The membership and assignments must be unchanged.
2. A one-shot TCP relay forwards a commit of **88 and true**. After receiving the upstream response, the relay closes the client's connection without returning an HTTP status. The client observes `RemoteDisconnected` and records `unknown`. It never retries or discards that attempt. The audit checks the relay's independent receipt, a fresh read through the elected node, a subsequent write of **99 and false**, and cleanup. Both fault controls stay outside the checker histories.
3. Offline replay reconstructs the expected requests and checks the observed election, health, voting identities, predicate groups, receipt, timestamps and endpoint values. It never sends archived requests to the cluster.

These experiments cover one host and a deliberate loss of the reply after the server commits. Cross-host partitions, Zero failure, cuts before commit and arbitrary graph traversals remain unverified. The older imported Dgraph example is separate.

<a id="db9"></a>
## Run DB9 on a disposable cloud database

[DB9](https://db9.ai/docs/architecture/) has its own distributed SQL execution layer on TiKV. The [runner](../../scripts/experiments/db9_duty.py) uses the PostgreSQL wire protocol, verifies the DB9 server version on each session, and rejects ordinary PostgreSQL. Use a dedicated test database with permission to create and drop tables. The runner never provisions an instance or changes billing.

Install the driver in a virtual environment. Supply `ISOVISTA_DB9_USER` (including the tenant prefix) and `ISOVISTA_DB9_PASSWORD` through the environment only for the live run. The [verified TLS connection](https://db9.ai/docs/connect/) uses `pg.db9.io:5433/postgres`. Use a new output directory for every command.

```sh
docker build -t isovista:duty .
python -m pip install 'psycopg[binary]==3.3.10' 'certifi==2026.7.22'
python scripts/experiments/db9_duty.py --live --output result/shift-db9
python scripts/experiments/db9_duty.py --recheck result/shift-db9 --output result/shift-db9-check
python scripts/experiments/db9_duty.py --report-only result/shift-db9 --output result/shift-db9-report
```

- **Isolation.** The [transaction control](https://db9.ai/docs/sql/transactions/) requests SERIALIZABLE and checks the downgrade warning (01000) and effective REPEATABLE READ before rolling back. The ten histories use five plans at READ COMMITTED and REPEATABLE READ. Each writer reads back its isolation and transaction ID. A third session checks both ends of the shift.
- **Same-row conflict.** A reads 0. B writes 2 and commits. A updates the same row and sees 1, then COMMIT fails with 40001. A new transaction must read 2 before writing 3. The observer verifies both committed values. This control stays outside the histories.
- **Evidence.** Inspect `calls.jsonl` for the ordered, timed requests and results, `controls.json` for the controls and `capture.json` for the environment, table, plan and history hashes. The [journal](../../scripts/experiments/duty_journal.py) flushes the commit request before dispatch. An unexpected error leaves an incomplete capture. Both offline modes replay the calls locally, reconcile actual rows with the plans and check the committed projections. Only recheck starts Java. Both work without DB9 credentials or a DB9 driver.
- **Recovery.** `images.json` identifies the original and checking CLI images. For interrupted live runs after DDL starts, inspect `cleanup.json` for the last confirmed state. If CREATE was sent but never acknowledged, the runner leaves ownership unresolved and skips DROP. Check the dedicated database before retrying with a new output directory.

With db9-server 0.1.0 (ed96ba8), only staggered differed between the two levels. At RC, B saw nobody left and rolled back. At RR, B still saw doctor 1 and committed. A rejected serial interpretation of an RR history does not establish an RR violation. These observations do not test cloud infrastructure failover.

<a id="ydb"></a>
## Check native YDB retries

The [YDB runner](../../scripts/experiments/ydb_duty.py) starts a [local YDB](https://ydb.tech/docs/en/quickstart) 26.2.1.14 container pinned by digest. It needs 3 GiB of container memory, a local Docker daemon and a free loopback port assigned by Docker. Run each command with a fresh output directory.

```sh
docker build -t isovista:duty .
python -m pip install 'ydb==3.39.1'
python scripts/experiments/ydb_duty.py --live --output result/shift-ydb
python scripts/experiments/ydb_duty.py --recheck result/shift-ydb --output result/shift-ydb-check
python scripts/experiments/ydb_duty.py --report-only result/shift-ydb --output result/shift-ydb-report
```

Three native Query Service sessions share a private table. The [client](../../scripts/experiments/ydb_session.py) records a fingerprint of each session and explicit transaction. The observer verifies returned rows, the final shift and table removal. Inspect `calls.jsonl` for the requests and responses and `controls.json` for two controls. This build rejected SnapshotReadWrite at BEGIN (400010). Under SerializableReadWrite a stale update aborted after another writer committed 2. The retry read 2 and committed 3.

In skew, spare and staggered, B's first commit returned [ABORTED](https://ydb.tech/docs/en/reference/ydb-sdk/ydb-status-codes) (400040) with lock invalidation issue 2001. Only this confirmed response permits one full retry here. A missing acknowledgement, UNDETERMINED (400170) or a deviation from the pinned schedule stops collection. The v2 [example](../../benchmarks/regression/duty-ydb-retry/history.json) records `ydb_aborted` and the native error code without a SQLSTATE.

Read `failures` and `schedule_complete` in `results.json` before comparing the terminal attempts. After retrying, B rolled back for the two-doctor cases and committed with doctor 3 still on duty for spare. Both serial controls completed without retries. Both offline modes replay the journal without the YDB SDK. Only recheck needs the CLI image. This experiment covers a single local server. Distributed failover remains unverified.

## CLI and evidence

Use JDK 11 with Maven and the native solver available.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/doctor-duty/skew.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/doctor-duty/skew.json benchmarks/doctor-duty/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/doctor-duty/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only duty-
```

The [plan](../../src/main/java/generator/literature/DutyPlan.java) uses `doctor-duty/v1`, `input.doctors` of 2 or 3 and `input.schedule` of `concurrent`, `staggered` or `serial`. The project's `db.isolation=TRANSACTION_SERIALIZATION` maps to JDBC level 8. The [collector](../../src/main/java/collector/DutyCollector.java) supports H2, POSTGRES-SAVE, MYSQL, MARIA, COCKROACHDB, YUGABYTEDB, OCEANBASE and both TiDB strategies and requires tracing. Use `--collect-only` to defer checks. Point `history.path` in a copy of the [offline configuration](../../benchmarks/doctor-duty/offline.properties) at a captured `history.json`.

1. Inspect `capture.json` for SQL, actual isolation, outcomes and the final shift. The [history](../../src/main/java/history/DutyHistory.java) and `trace.jsonl` include both actors. A zero count triggers `rolled_back`. For v1 histories, a confirmed serialization error at commit with SQLSTATE 40001 under JDBC SERIALIZABLE is recorded as `serialization_failure`. InnoDB count deadlocks use the separate `deadlock` outcome described above. CockroachDB, YugabyteDB and YDB use v2 retries.
2. `duty_diff.json` records the initial and final rosters, both reads, outcomes and `covered`. Incomplete observations, ambiguous outcomes or inconsistent rosters skip both checks.
3. The [projection](../../src/main/java/checker/PolySI/DutyProjection.java) uses one register per doctor. A successful conditional update reads version 0 and writes 1. The count determines the other doctors' versions because the roster is closed, every doctor starts on duty and only these two updates can occur. Only committed transactions enter `duty_versions.txt`. On rejection inspect `bug_0/conflict.dot` for RW edges on doctors 1 and 2.

Fixed histories cover [an empty shift](../../benchmarks/regression/duty-skew/history.json), [a third doctor](../../benchmarks/regression/duty-spare/history.json), [a serial rollback](../../benchmarks/regression/duty-serial/history.json), [two serial commits](../../benchmarks/regression/duty-serial-spare/history.json) [a serialization failure](../../benchmarks/regression/duty-abort/history.json) and [a deadlock](../../benchmarks/regression/duty-deadlock/history.json).
