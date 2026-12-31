# Save and replay a register workload

From the repository root with JDK 25, generate a `general` or [YCSB point](#ycsb-point-operations) plan. It fixes operations and write versions. Interleaving, read values and commits may change.

[SmallBank](#smallbank-transactions) uses an explicit seedless plan. [Range inserts](predicates.md#range-insert) and other predicates use their own JSON formats and fixed schedules.

## Generate and inspect offline

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/demo-plans examples/plans/two-sessions.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan result/demo-plans/point-1-history-1.json --sha256 e07d1819377505464d328cbf18140905944f81ef83bb10fc71a3b1d2feebd70d
```

Use a fresh directory. The commands run offline. The [fixture](../../examples/plans/two-sessions.json) has two sessions, two pending transactions and six operations. JDBC fills the reads during execution. In `--load-plan` output `attempts` and `retries` are `unknown` because JDBC retries conflict-aborted transactions at runtime.

Each `manifest.jsonl` entry records the file name, root seed, one-based history index, `instance_id` and `plan_sha256`. Use a trusted digest with `--sha256` on load or execution to detect changes to otherwise valid plans.

## Execute a saved file

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan examples/plans/two-sessions.json examples/plans/h2.properties
```

The [H2 configuration](../../examples/plans/h2.properties) uses an in-memory database and PolySI. Execution requires the native MonoSAT runtime. If you only have Docker, build the [test environment](../../ROADMAP.md) and run the packaged JAR in that image from the repository root.

```sh
docker run --rm -v "${PWD}:/workspace" -w /workspace isovista-test-env:local java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan examples/plans/two-sessions.json examples/plans/h2.properties
```

On another database, grant create and drop privileges on a dedicated instance. Use `workload.skipgeneration=false` and `history.type=text`. The plan replaces the scan and runs once. Add [`--collect-only`](capture-registers.md) to defer checking.

Regular generation also saves plans before collection. Look under `result/<run_id>/plans/` or, after a failure, `current/plans/`. For a committed text or Elle history use `workload.skipgeneration=true` and `history.path` instead.

## Reproduce a scan

Copy [the workload properties](../../examples/plans/two-sessions.properties) and set these values in the copy.

```properties
workload.seed=42
workload.history=2
workload.variable=distribution
workload.distribution=[uniform,zipf,hotspot]
```

This produces six files. Reordering the points changes names and preserves the bytes for each point and history index. Other axes are `session`, `transaction`, `operation`, `key`, `readproportion` and `seed`. Without a seed the batch chooses one signed 64-bit value and records it.

For new short workloads consider [`workload.sampling=split`](run-si-experiment.md#compare-updates-with-a-shared-predecessor). It selects `general/v2`, mixing session and purpose into separate seeds before sampling. Omit it to reproduce the original `general/v1` bytes.

## Directed register plans

[Directed synthesis](run-si-experiment.md#synthesize-register-plans-and-compare-schedules) writes `rw-register/v1` with generator `directed/v1`. The operation lists are constructed directly. No random stream is sampled. The signed seed rotates the key labels. The read ratio gives the actual fraction of reads. The history index is a nonempty bit mask in the order of `GOALS` in [directed.py](../../scripts/experiments/directed.py).

The [plan](../../examples/plans/directed.json) and [schedule](../../examples/plans/directed.schedule.json) cover all seven deterministic behaviours. Keep them together. Java checks the canonical identity. Python reconstructs the recipe and verifies the gates. A serial control changes the schedule and expectation only.

The [graph compiler](run-si-experiment.md#compile-a-dependency-graph) and [version-order experiment](run-si-experiment.md#solve-version-and-session-orders) use separate history indices. The latter archives constraints alongside the plan. Its [variable-length example](../../examples/plans/directed-variable.json) has sessions of lengths 3, 2 and 1. In [`directed/v2`](run-si-experiment.md#variable-sessions-and-repeated-writes) only, `transactions` and `operations` denote maxima. The wire format stays at v1.

## Version 1 format

- Preserve the exact UTF-8 JSON bytes, including field order, number spelling and the final LF. [TransactionPlan](../../src/main/java/generator/general/TransactionPlan.java) validates the file. [PlanSpec](../../src/main/java/generator/general/PlanSpec.java) defines the generator parameters and identity.
- Session and transaction IDs start at 1. Write versions start at 1 per key in traversal order. Zero denotes initialization.
- Leave `waits` empty. Supply [cross-session gates](capture-registers.md) via `--schedule`.

## Workload defaults

From the checkout root, install the experiment dependencies and build the CLI image. Each run uses a fresh local output directory and a disposable container without network access.

```bash
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:ser .
python scripts/experiments/workloads.py rw-register --output result/default-register
python scripts/experiments/workloads.py list-append --output result/default-list
python scripts/experiments/workloads.py blind-write --output result/default-blind
python scripts/experiments/workloads.py ycsb --output result/default-ycsb
python scripts/experiments/workloads.py smallbank --output result/default-bank
```

| Workload | What the default runs | Expected verdict |
| --- | --- | --- |
| [rw-register](../../benchmarks/workloads/rw-register/benchmark.yaml) | Execute the saved two-session register plan on in-memory H2 at read committed. Check the committed projection with PolySI | Unknown |
| [list-append](../../benchmarks/workloads/list-append/benchmark.yaml) | Import the positive EDN fixture directly and check it with Elle TCC | Accept |
| [blind-write](../../benchmarks/workloads/blind-write/benchmark.yaml) | Execute four single-operation transactions on one preloaded key across two H2 sessions. Check the committed projection with PolySER | Unknown |
| [ycsb](../../benchmarks/workloads/ycsb/benchmark.yaml) | Run 24 single-record transactions in two H2 sessions. Check with PolySI | Unknown |
| [smallbank](../../benchmarks/workloads/smallbank/benchmark.yaml) | Execute nine business transactions on H2 and check committed versions with PolySER | Unknown |

### YCSB point operations

For ordered reads with a concurrent insert, use the separate [YCSB Scan plan](ycsb-scan.md).

The [default](../../benchmarks/workloads/ycsb/default.properties) takes the read/update mix from [YCSB workload A](https://github.com/brianfrankcooper/YCSB/blob/master/workloads/workloada). Each record has one BIGINT field. Preload keys 1 through 8 with zero, then issue a single SELECT or UPDATE per transaction. Each update assigns a new positive version for that key. Seed 42 yields 12 reads and 12 updates. Concurrent read results remain unknown until execution.

Use the [plan commands](#generate-and-inspect-offline) with `workload.type=ycsb` and `workload.operation=1`. The other register parameters retain their domains, including read probability [0,1] and uniform, zipf (default exponent 1.5) or hotspot sampling. The sampler is IsoVista's own. This subset omits multi-field payloads, YCSB key scrambling, inserts, deletes, scans and read-modify-write. The empty-table POSTGRES strategy is incompatible. Use POSTGRES-SAVE for PostgreSQL.

### SmallBank transactions

Use the separate [Balance and Amalgamate experiment](predicates.md#smallbank-balance) for name lookup, three-table joins and non-locking reads across a transfer.

The [plan](../../benchmarks/workloads/smallbank/plan.json) adapts the [five SmallBank programs](https://www.vldb.org/pvldb/vol14/p2141-vandevoort.pdf#page=3) to point operations. Customers have fixed numeric IDs from 1 through `accounts`. Savings for customer i uses key 2i−1 and checking uses 2i. This omits customer-name lookups, joins and predicate checks. All amounts are signed 64-bit integer cents. Each row starts at `initialCents` (nonnegative) and version 0. Each inner array is one session, each command a separate JDBC transaction. The executor locks the rows it reads with SELECT FOR UPDATE, including for BALANCE.

| Command | Read and write rules |
| --- | --- |
| BALANCE | Read savings and checking, return their sum |
| DEPOSIT_CHECKING | Add positive `cents` to checking |
| TRANSACT_SAVINGS | Add nonzero signed `cents` to savings. Roll back without retry if the result would be negative |
| AMALGAMATE | Read both source balances and a different customer’s target checking. Set both sources to zero and add their sum to target checking |
| WRITE_CHECK | Read both balances. Deduct positive `cents` from checking, plus 100 cents if the combined balance is smaller than the check. Checking may go negative |

Use `--load-plan` or `--execute-plan` with the explicit JSON and [ordinary execution settings](#execute-a-saved-file). Supported strategies are H2 and POSTGRES-SAVE, with trace enabled and no schedule file. The input bytes are archived unchanged. There is no sampling seed. IDs are assigned in session order from 1. Every write stores the transaction ID as its version, even when the amount is unchanged. The checker receives only (key, version) operations in `history.txt`. Use `trace.jsonl` for amounts, retries and rollbacks.

In `capture.json`, inspect `outcomes` and `smallbank`. The ledger checks read versions against committed writes, nonnegative savings, final rows and total funds against the initial total plus committed deltas. The default starts with 6000 cents. Deposits and withdrawals cancel, moving funds preserves the sum, and the two checks cost 2200 and 100 cents including the penalty. Transaction 6 rolls back. Eight commits leave 3700 cents. The workload runner checks all six final balances independently of the isolation verdict. Only the committed version history can be imported for offline checking.

### Inspect the archive

Each output contains the manifest, input snapshot and digest, image ID, configuration, console log and `run_default/run.json`. For H2 inspect `run_default/captures/capture-1/`. Unknown cases can accept or reject. Inconclusive checks and known mismatches return nonzero. Use the [experiment runner](run-si-experiment.md) for performance comparisons.

### Check compatibility

Use `--checker` with a [catalog](../../src/main/resources/isovista-checkers.json) configuration key from `--list-checkers`. A different compatible checker changes the expectation to unknown. Check that its isolation matches your question.

[Workload tests](../../scripts/experiments/test_workloads.py) verify the default and incompatible choice of each manifest, including refusal before creating output or starting Docker. They also check the SmallBank rollback and balances.
