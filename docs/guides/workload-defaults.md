# Run a workload default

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

## YCSB point operations

For ordered reads with a concurrent insert, use the separate [YCSB Scan plan](ycsb-scan.md).

The [default](../../benchmarks/workloads/ycsb/default.properties) takes the read/update mix from [YCSB workload A](https://github.com/brianfrankcooper/YCSB/blob/master/workloads/workloada). Each record has one BIGINT field. Preload keys 1 through 8 with zero, then issue a single SELECT or UPDATE per transaction. Each update assigns a new positive version for that key. Seed 42 yields 12 reads and 12 updates. Concurrent read results remain unknown until execution.

Use the [plan commands](transaction-plans.md) with `workload.type=ycsb` and `workload.operation=1`. The other register parameters retain their domains, including read probability [0,1] and uniform, zipf (default exponent 1.5) or hotspot sampling. The sampler is IsoVista's own. This subset omits multi-field payloads, YCSB key scrambling, inserts, deletes, scans and read-modify-write. The empty-table POSTGRES strategy is incompatible. Use POSTGRES-SAVE for PostgreSQL.

## SmallBank transactions

Use the separate [Balance and Amalgamate experiment](smallbank-balance.md) for name lookup, three-table joins and non-locking reads across a transfer.

The [plan](../../benchmarks/workloads/smallbank/plan.json) adapts the [five SmallBank programs](https://www.vldb.org/pvldb/vol14/p2141-vandevoort.pdf#page=3) to point operations. Customers have fixed numeric IDs from 1 through `accounts`. Savings for customer i uses key 2i−1 and checking uses 2i. This omits customer-name lookups, joins and predicate checks. All amounts are signed 64-bit integer cents. Each row starts at `initialCents` (nonnegative) and version 0. Each inner array is one session, each command a separate JDBC transaction. The executor locks the rows it reads with SELECT FOR UPDATE, including for BALANCE.

| Command | Read and write rules |
| --- | --- |
| BALANCE | Read savings and checking, return their sum |
| DEPOSIT_CHECKING | Add positive `cents` to checking |
| TRANSACT_SAVINGS | Add nonzero signed `cents` to savings. Roll back without retry if the result would be negative |
| AMALGAMATE | Read both source balances and a different customer’s target checking. Set both sources to zero and add their sum to target checking |
| WRITE_CHECK | Read both balances. Deduct positive `cents` from checking, plus 100 cents if the combined balance is smaller than the check. Checking may go negative |

Use `--load-plan` or `--execute-plan` with the explicit JSON and [ordinary execution settings](transaction-plans.md#execute-a-saved-file). Supported strategies are H2 and POSTGRES-SAVE, with trace enabled and no schedule file. The input bytes are archived unchanged. There is no sampling seed. IDs are assigned in session order from 1. Every write stores the transaction ID as its version, even when the amount is unchanged. The checker receives only (key, version) operations in `history.txt`. Use `trace.jsonl` for amounts, retries and rollbacks.

In `capture.json`, inspect `outcomes` and `smallbank`. The ledger checks read versions against committed writes, nonnegative savings, final rows and total funds against the initial total plus committed deltas. The default starts with 6000 cents. Deposits and withdrawals cancel, moving funds preserves the sum, and the two checks cost 2200 and 100 cents including the penalty. Transaction 6 rolls back. Eight commits leave 3700 cents. The workload runner checks all six final balances independently of the isolation verdict. Only the committed version history can be imported for offline checking.

## Inspect the archive

The register defaults use actual JDBC executions. The list-append default is an imported history and makes no database connection. The Java [plan generator](transaction-plans.md) can reproduce the general and YCSB register files from the properties referenced by each manifest. The blind-write example fixes the read proportion to zero and uses distinct write values.

Each output contains the workload manifest, a frozen input and digest, image ID, configuration, console log and `run_default/run.json`. For H2, inspect `run_default/captures/capture-1/` for the executed operations. A completed observation on an unknown case can be either accept or reject. Inconclusive runs and known-case mismatches return nonzero. These runs check default instances. For controlled performance comparisons use the [experiment runner](run-si-experiment.md).

## Check compatibility

Use `--checker` with the configuration key printed by `--list-checkers`. Changing the checker makes the expectation unknown. The following deliberately incompatible commands fail before Docker starts or an output directory is created.

```bash
python scripts/experiments/workloads.py rw-register --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-register
python scripts/experiments/workloads.py list-append --checker POLYSI_SERIALIZABLE --output result/invalid-list
python scripts/experiments/workloads.py blind-write --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-blind
python scripts/experiments/workloads.py ycsb --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-ycsb
python scripts/experiments/workloads.py smallbank --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-bank
```

The workload selector checks the declared input format against the [checker catalog](../../src/main/resources/isovista-checkers.json). Format compatibility alone cannot prove that two checkers enforce equivalent isolation semantics.
