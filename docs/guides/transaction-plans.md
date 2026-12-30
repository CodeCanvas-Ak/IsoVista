# Save and replay a register workload

Run the commands from the repository root with JDK 11. A plan fixes each session's operations, including the values it will write. Database scheduling, read results and commit outcomes can differ between runs.

For controlled SQL scans use the [range-insert plan](range-insert.md), which records complete row sets in a separate format.

The generator supports `general` and [single-operation YCSB](workload-defaults.md#ycsb-point-operations). [SmallBank](workload-defaults.md#smallbank-transactions) uses an explicit business plan with the same load and execution commands. Its balances depend on JDBC reads and its manifest omits the seed.

## Generate and inspect offline

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/demo-plans examples/plans/two-sessions.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan result/demo-plans/point-1-history-1.json --sha256 e07d1819377505464d328cbf18140905944f81ef83bb10fc71a3b1d2feebd70d
```

Use a new output directory each time. Neither command connects to a database or starts a checker. The [example](../../examples/plans/two-sessions.json) has two sessions, two pending transactions and six operations. The loader reconstructs fresh transactions directly from the file. Reads have no value until JDBC supplies one.

Each line of `manifest.jsonl` identifies one file, its root seed, one-based history index, generation identity (`instance_id`) and exact file digest (`plan_sha256`). Pass the digest from a trusted copy of the manifest to either loading command. Without `--sha256`, the loader validates the format and invariants but cannot detect every change to an otherwise valid operation.

## Execute a saved file

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan examples/plans/two-sessions.json examples/plans/h2.properties
```

The [H2 configuration](../../examples/plans/h2.properties) uses an in-memory database and PolySI. Execution requires the native MonoSAT runtime. If you only have Docker, build the [test environment](../../ROADMAP.md) and run the packaged JAR in that image from the repository root.

```sh
docker run --rm -v "${PWD}:/workspace" -w /workspace isovista-test-env:local java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan examples/plans/two-sessions.json examples/plans/h2.properties
```

For another database, supply a dedicated test instance with table creation and cleanup privileges. Set `workload.skipgeneration=false` and use `history.type=text`. The file supplies all workload parameters and replaces any scan. This runs exactly one collection followed by checking. To replay a particular history again, pass that plan file explicitly.

Running a normal generation config without flags also saves each plan before collection. Find the files and manifest under `result/<run_id>/plans/` with the default output settings. A failed run can leave them under `current/plans/`. The run manifest lists these artifacts. Imported text and Elle histories still use `workload.skipgeneration=true` and `history.path`.

## Reproduce a scan

Copy [the workload properties](../../examples/plans/two-sessions.properties) and set these values in the copy.

```properties
workload.seed=42
workload.history=2
workload.variable=distribution
workload.distribution=[uniform,zipf,hotspot]
```

This produces six files. Reordering the three points changes file names, while each matching point and history index retains its identity and bytes. The other supported axes are `session`, `transaction`, `operation`, `key`, `readproportion` and `seed`. Omitting the signed 64-bit seed chooses one for the whole batch and records it. Session, transaction, operation and key counts must be positive. The number of operations per plan and the number of plans must each fit a signed 32-bit integer. Allow enough memory for one plan, its serialization and its working history.

## Directed register plans

[Directed synthesis](run-si-experiment.md#synthesize-register-plans-and-compare-schedules) writes `rw-register/v1` with generator `directed/v1`. The operation lists are constructed directly. No random stream is sampled. The signed seed rotates the key labels. The read ratio gives the actual fraction of reads. The history index is a nonempty bit mask in the order of `GOALS` in [directed.py](../../scripts/experiments/directed.py).

The instance ID hashes the compact UTF-8 JSON array of generator name, canonical parameters, history index and sessions, without a trailing newline. The plan seed is the signed first 64 bits. Java verifies this identity and the register format. The Python experiment runner additionally reconstructs the goal recipe and requires the corresponding schedule. Keep the schedule with the plan. A serial control changes only the separate schedule and its expected verdict. See the [plan](../../examples/plans/directed.json) and [schedule](../../examples/plans/directed.schedule.json) for all seven deterministic coverage goals.

[Variable-length directed plans](run-si-experiment.md#variable-sessions-and-repeated-writes) keep wire version 1 and use the `directed/v2` generator. The [fixture](../../examples/plans/directed-variable.json) contains sessions of lengths 3, 2 and 1. For this generator only, `transactions` and `operations` are the observed maxima. Java checks both maxima, nonempty lists, sequential write values, the actual read ratio and the canonical identity before execution. Existing generators retain their exact rectangular dimensions. The version-order experiment uses history index 20000 and archives constraints separately from the plan.

## Version 1 format

- Each file is compact UTF-8 JSON with one final LF. Field order and number spelling follow the checked-in fixture. Keep the original bytes. Unknown versions, reordered IDs, invalid writes, extra fields and noncanonical encodings fail before connection.
- For the general generator, the identity hashes the versioned template and generator, seed, normalized parameters, distribution settings and history index. [PlanSpec](../../src/main/java/generator/general/PlanSpec.java) defines the exact encoding. The first 64 bits of the SHA-256 digest seed per-session WELL19937c streams for read selection and key sampling. Zipf uses exponent 1.5. Hotspot selects the first `floor((keys - 1) * 0.2) + 1` keys with probability 0.8. A one-key workload always selects that key.
- Sessions and globally unique transaction IDs start at 1. Array order gives operation order within a transaction. Business writes count up from 1 per key in session, transaction and operation order. Zero belongs to the initial state.
- The reserved `waits` array must be empty. For controlled interleavings use a [separate schedule](capture-registers.md) when executing the plan.
