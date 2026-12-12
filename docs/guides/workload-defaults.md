# Run a workload default

From the checkout root, install the experiment dependencies and build the CLI image. Each run uses a fresh local output directory and a disposable container without network access.

```bash
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:ser .
python scripts/experiments/workloads.py rw-register --output result/default-register
python scripts/experiments/workloads.py list-append --output result/default-list
python scripts/experiments/workloads.py blind-write --output result/default-blind
python scripts/experiments/workloads.py ycsb --output result/default-ycsb
```

| Workload | What the default runs | Expected verdict |
| --- | --- | --- |
| [rw-register](../../benchmarks/workloads/rw-register/benchmark.yaml) | Execute the saved two-session register plan on in-memory H2 at read committed. Check the committed projection with PolySI | Unknown |
| [list-append](../../benchmarks/workloads/list-append/benchmark.yaml) | Import the positive EDN fixture directly and check it with Elle TCC | Accept |
| [blind-write](../../benchmarks/workloads/blind-write/benchmark.yaml) | Execute four single-operation transactions on one preloaded key across two H2 sessions. Check the committed projection with PolySER | Unknown |
| [ycsb](../../benchmarks/workloads/ycsb/benchmark.yaml) | Run 24 single-record transactions in two H2 sessions. Check with PolySI | Unknown |

## YCSB point operations

The [default](../../benchmarks/workloads/ycsb/default.properties) takes the read/update mix from [YCSB workload A](https://github.com/brianfrankcooper/YCSB/blob/master/workloads/workloada). Each record has one BIGINT field. Preload keys 1 through 8 with zero, then issue a single SELECT or UPDATE per transaction. Each update assigns a new positive version for that key. Seed 42 yields 12 reads and 12 updates. Concurrent read results remain unknown until execution.

Use the [plan commands](transaction-plans.md) with `workload.type=ycsb` and `workload.operation=1`. The other register parameters retain their domains, including read probability [0,1] and uniform, zipf (default exponent 1.5) or hotspot sampling. The sampler is IsoVista's own. This subset omits multi-field payloads, YCSB key scrambling, inserts, deletes, scans and read-modify-write. The empty-table POSTGRES strategy is incompatible. Use POSTGRES-SAVE for PostgreSQL.

The register defaults use actual JDBC executions. The list-append default is an imported history and makes no database connection. The Java [plan generator](transaction-plans.md) can reproduce the register files from the properties referenced by each manifest. The blind-write example fixes the read proportion to zero and uses distinct write values.

Each output contains the workload manifest, a frozen input and digest, image ID, configuration, console log and `run_default/run.json`. For H2, inspect `run_default/captures/capture-1/` for the executed operations. A completed observation on an unknown case can be either accept or reject. Inconclusive runs and known-case mismatches return nonzero. These runs check default instances. For controlled performance comparisons use the [experiment runner](run-si-experiment.md).

## Check compatibility

Use `--checker` with the configuration key printed by `--list-checkers`. Changing the checker makes the expectation unknown. The following deliberately incompatible commands fail before Docker starts or an output directory is created.

```bash
python scripts/experiments/workloads.py rw-register --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-register
python scripts/experiments/workloads.py list-append --checker POLYSI_SERIALIZABLE --output result/invalid-list
python scripts/experiments/workloads.py blind-write --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-blind
python scripts/experiments/workloads.py ycsb --checker ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY --output result/invalid-ycsb
```

The workload selector checks the declared input format against the [checker catalog](../../src/main/resources/isovista-checkers.json). Format compatibility alone cannot prove that two checkers enforce equivalent isolation semantics.
