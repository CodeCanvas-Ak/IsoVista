# Record a register workload

Use JDK 11 and run the commands from the repository root. Build with `mvn -B -DskipTests package`. The [plan guide](transaction-plans.md) explains the input format.

## Observe two reads in one transaction

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --collect-only --execute-plan examples/plans/repeat-read.json --schedule examples/plans/repeat-read.schedule.json examples/plans/h2.properties
```

This command executes a [two-session plan](../../examples/plans/repeat-read.json) on an in-memory H2 database. It skips checker discovery. The [schedule](../../examples/plans/repeat-read.schedule.json) makes transaction 2 wait for the first read by transaction 1. Transaction 2 writes 1, reads back its write and commits. Only then can transaction 1 perform its second read.

To repeat on a dedicated PostgreSQL test database, use a local properties file with these settings and supply local JDBC credentials. The collector creates a private table under the `dbtest` schema and preloads zero values. Run once for each isolation level.

```properties
db.type=POSTGRES-SAVE
db.url=jdbc:postgresql://127.0.0.1:5432/postgres
db.isolation=TRANSACTION_READ_COMMITTED
# Change to TRANSACTION_REPEATABLE_READ for the second run.
workload.skipgeneration=false
history.type=text
```

Check that both transactions committed and the schedule completed. For this example, expect transaction 1 to read `0,1` under read committed and `0,0` under repeatable read. An SI violation under read committed does not imply a database defect.

## Read the archive

In the run directory, `run.json` lists each capture in order, even when histories have identical hashes. A collection-only run has status `collected`, no checker results and no pass verdict. To run the usual checks immediately, omit `--collect-only` and supply `checker.isolation` and the checker runtime. For generated workloads, use a normal generation config with or without `--collect-only`.

Each `captures/capture-N/` contains the following files.

| File | Use |
| --- | --- |
| `capture.json` | Match the plan file and SHA-256, database and driver versions, requested and actual JDBC isolation, retry limit, terminal outcomes and elapsed time. The committed count excludes transaction 0. |
| `history.txt` | Recheck the confirmed transactions using the text importer. Initial writes belong to transaction 0. Compare the file SHA-256 with the capture record before reuse. |
| `trace.jsonl` | Inspect session setup, attempts, waits, SQL requests, returned values, affected rows, commit requests, rollbacks and outcomes. Attempt numbers start at zero. Times are monotonic nanoseconds relative to this capture. |
| `schedule.json` | When supplied, the exact wait rules used for this execution. Operation positions are one-based. An `after_op` of zero waits for commit confirmation. |

The schedule is a separate input to `--execute-plan`. It leaves the plan digest unchanged. Cycles, missing references and unsupported signals fail before connection. A participant rollback invalidates the schedule. Waits time out after ten seconds.

An `incomplete` marker means the capture cannot be used for checking. A failed run leaves evidence in `current/`, moved to `workspaces/cli_previous_<uid>/` by the next run. A lost commit response can leave the transaction in `commit_unknown`. Inspect the database before attempting another run. Trace output is buffered and flushed at each attempt outcome. A hard stop can lose the unfinished tail.

Use `--no-trace` to measure the same workload without detailed events. It still preserves plans, transaction outcomes and committed histories. Compare `elapsed_ns` for repeated executions of the same plan under the same settings. This includes connection setup, table preparation, execution, cleanup, validation and history output. It excludes checker time.
