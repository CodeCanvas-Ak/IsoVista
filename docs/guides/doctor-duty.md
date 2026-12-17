# Reproduce write skew on a hospital shift

Two doctors each change their own status to reserve. Both check the same shift, each sees the other doctor on duty, and both commit. A new connection sees an empty shift. How can two successful checks leave nobody on duty?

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

## CLI and evidence

Use JDK 11 with Maven and the native solver available.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/doctor-duty/skew.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/doctor-duty/skew.json benchmarks/doctor-duty/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/doctor-duty/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only duty-
```

The [plan](../../src/main/java/generator/literature/DutyPlan.java) uses `doctor-duty/v1`, `input.doctors` of 2 or 3 and `input.schedule` of `concurrent`, `staggered` or `serial`. For the concurrent schedule, the project's `db.isolation=TRANSACTION_SERIALIZATION` maps to JDBC level 8. The [collector](../../src/main/java/collector/DutyCollector.java) supports H2, POSTGRES-SAVE, MYSQL and MARIA and requires tracing. Use `--collect-only` to defer checks. Point `history.path` in a copy of the [offline configuration](../../benchmarks/doctor-duty/offline.properties) at a captured `history.json`.

1. Inspect `capture.json` for SQL, actual isolation, outcomes and the final shift. The [history](../../src/main/java/history/DutyHistory.java) and `trace.jsonl` include both attempts. A zero count triggers `rolled_back`. Only a confirmed serialization error at commit with SQLSTATE 40001 under JDBC SERIALIZABLE is recorded as `serialization_failure`. InnoDB count deadlocks use the separate `deadlock` outcome described above. Other SQL failures stop capture. There is no retry.
2. `duty_diff.json` records the initial and final rosters, both reads, outcomes and `covered`. Incomplete observations, ambiguous outcomes or inconsistent rosters skip both checks.
3. The [projection](../../src/main/java/checker/PolySI/DutyProjection.java) uses one register per doctor. A successful conditional update reads version 0 and writes 1. The count determines the other doctors' versions because the roster is closed, every doctor starts on duty and only these two updates can occur. Only committed transactions enter `duty_versions.txt`. On rejection inspect `bug_0/conflict.dot` for RW edges on doctors 1 and 2.

Fixed histories cover [an empty shift](../../benchmarks/regression/duty-skew/history.json), [a third doctor](../../benchmarks/regression/duty-spare/history.json), [a serial rollback](../../benchmarks/regression/duty-serial/history.json), [two serial commits](../../benchmarks/regression/duty-serial-spare/history.json) [a serialization failure](../../benchmarks/regression/duty-abort/history.json) and [a deadlock](../../benchmarks/regression/duty-deadlock/history.json).
