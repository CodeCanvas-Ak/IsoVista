# Reproduce SI and serializability comparisons

Run from the checkout root with Python 3.10+ and a local Linux Docker engine supporting CPU, memory and swap limits. Use fresh output directories. Keep the machine quiet while timing.

| Task | Start here |
| --- | --- |
| Compare checkers on files | [Viper latency](#measure-viper-tail-latency) · [Input order](#compare-viper-input-order) · [Serializability](#compare-serializability-checkers) |
| Capture PostgreSQL histories | [Disposable instance](#capture-postgresql-histories-and-compare-them) · [Sweep](#preview-a-parameter-sweep) · [Changed reads](#locate-changed-reads) |
| Reuse an archive | [Resume](#resume-and-regenerate) · [Interrupted capture](#recover-an-interrupted-capture) · [Replay and recapture](#verify-replay-and-recapture) |
| Explore behaviour | [Coverage](#register-behaviour-coverage) · [Adaptive campaign](#run-an-adaptive-coverage-campaign) · [Write conflicts](#exercise-conflicting-register-writes) |
| Control the schedule | [Directed plans](#synthesize-register-plans-and-compare-schedules) · [Dependency graphs](#compile-a-dependency-graph) · [Multiple writers](#solve-version-and-session-orders) |
| Investigate a checker | [Small histories](#enumerate-small-si-histories) · [SMT_SI](#how-smt_si-confirms-a-register-acceptance) · [PolySI](#measure-polysi-composition-memory) |

## Import text histories

```bash
python -m pip install -r scripts/experiments/requirements.txt
docker build --build-arg "ISOVISTA_COMMIT=$(git rev-parse HEAD)" -t isovista:matrix .
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison
```

[run.py](../../scripts/experiments/run.py) uses schema v1 for text imports and v2 for PostgreSQL captures. [sweep.py](../../scripts/experiments/sweep.py) expands a v2 matrix. Choose one [register checker group](../../scripts/experiments/protocol.py) per experiment. The [SI preset](../../benchmarks/experiments/si-comparison.yaml) runs PolySI, SMT_SI and Viper three times each on two histories. For v1 the transaction count includes explicit ID 0 and excludes −1. For captures use the committed business count.

The runner freezes inputs and the image ID. Each check gets a fresh container and JVM. This preset uses one CPU quota, 2 GiB and zero swap, with a 240-second wall deadline per check. Inspect recorded cgroup limits before comparing runs. Timeouts and OOM events are separate outcomes. Forced termination can leave the final peak unavailable.

## Measure Viper tail latency

The [Viper preset](../../benchmarks/experiments/viper-tail.yaml) alternates a positive control and the archived Dgraph rejection for five rounds under the same budget. No database runs.

```bash
docker tag isovista:matrix isovista:viper-tail
python scripts/experiments/run.py benchmarks/experiments/viper-tail.yaml --output result/viper-tail
python scripts/experiments/analyze.py result/viper-tail
```

Read `analysis/report.md`, `measurements.csv` and `stages.csv` together. Stage summaries include completed unknown cases grouped by actual verdict. Known-case timing plots require the expected verdict.

| Metric | Interpretation |
| --- | --- |
| `wall_ms` | Elapsed time from container start through exit, including startup and archiving. |
| `checker_ms` | Java checker duration. Viper includes history conversion and the Python subprocess. |
| `cpu_ms` | CPU consumed across the container through the post-Java sample. Read from cgroup v2 `usage_usec` or v1 `cpuacct.usage`. Multiple cores can accumulate more CPU time than elapsed time. |
| `peak_cgroup_bytes` | Whole-container peak, including children and charged caches. |

Keep [metric scopes](../plans/checking-and-analysis.md#metrics) separate. CLI profile `memory(KB)` records the largest observed JVM heap or individual Viper/Elle RSS sample in 1024-byte units. At a repeated point memory takes the maximum and time the mean. Other threads contribute to shared heap use. Native allocations and isolated worker heaps fall outside it. `runtime_info.csv` samples JVM heap plus registered child RSS. For whole jobs use `peak_cgroup_bytes`.

In `summary.csv`, known cases require verified limits, consistent parsed histories and matching verdicts. Each metric has its own `_count`. Missing values stay blank. Report timeouts separately. A nearest-rank P95 with five samples is the maximum.

Viper algorithm 6 accumulates `Solving` and `Encoding` across bounded passes. The per-pass times in `console.log` already include both phases.

### Compare Viper input order

Copy the trusted preset and set `viper_hash_seed` to compare a fixed ordering with the baseline.

```bash
python -c "from pathlib import Path; p=Path('result/viper-seeded.yaml'); p.parent.mkdir(exist_ok=True); p.open('x').write(Path('benchmarks/experiments/viper-tail.yaml').read_text() + '\nviper_hash_seed: 1\n')"
python scripts/experiments/run.py result/viper-seeded.yaml --output result/viper-seeded
```

Use a seed from 1 through 4294967295. Only Viper containers receive `PYTHONHASHSEED`. Check `limits.txt` and `measurements.csv` against the manifest. Blank means no recorded override.

Python set iteration affects pruning and edge order. Fixing the hash seed can stabilize iteration within one image. MonoSAT can still vary. Choose the seed in advance, keep the image ID, hashes, budget and repeats fixed, then compare verdicts, medians and P95.

## Check sparse transaction IDs

For the sparse-ID regression, run the two native checkers in the built image.

```bash
docker run --rm --network none --entrypoint java isovista:matrix -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite --strict benchmarks/regression --only sparse
```

The native adapter compacts increasing text transaction IDs for serialization and keeps original IDs in the run record, fingerprint and counterexample. This protects an equivalent sparse fixture that previously aborted SMT_SI. The first ID and within-session order still matter.

## Compare serializability checkers

The [SER preset](../../benchmarks/experiments/ser-comparison.yaml) compares native SMT_SER with Java PolySER on two text fixtures. Use a tag matching the YAML.

```bash
docker tag isovista:matrix isovista:ser
docker run --rm --network none --entrypoint java isovista:ser -jar DBTest-1.0-SNAPSHOT-shaded.jar --list-checkers
python scripts/experiments/run.py benchmarks/experiments/ser-comparison.yaml --output result/ser-comparison
python scripts/experiments/analyze.py result/ser-comparison
```

Use committed histories with identifiable source writes and distinct write values per key. Agreement on two fixtures cannot establish general equivalence.

[ser-captured.yaml](../../benchmarks/experiments/ser-captured.yaml) covers `TRANSACTION_SERIALIZATION`, `TRANSACTION_REPEATABLE_READ` (including [write skew](../../examples/plans/write-skew.json)) and `TRANSACTION_READ_COMMITTED`. [ser-sweep.yaml](../../benchmarks/experiments/ser-sweep.yaml) sweeps PostgreSQL SERIALIZABLE.

## Capture PostgreSQL histories and compare them

The [capture preset](../../benchmarks/experiments/si-captured.yaml) needs `isovista:matrix` and an isolated PostgreSQL 16 test database with schema and table creation and deletion privileges. The Bash subshell publishes no port. Only collectors join the database network. Checkers run offline.

**For every later PostgreSQL example**, replace the `run.py` line inside this block with the desired command(s). The subshell removes the database and its environment on exit.

```bash
(
  set -eu
  export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
  pg=$(docker run --rm -d --network none -e POSTGRES_PASSWORD postgres:16-alpine)
  trap 'docker stop "$pg" >/dev/null' EXIT
  for attempt in $(seq 1 30); do
    docker exec "$pg" pg_isready -h 127.0.0.1 -U postgres >/dev/null && break
    sleep 1
  done
  docker exec "$pg" pg_isready -h 127.0.0.1 -U postgres
  export ISOVISTA_PG_TEST_NETWORK="container:$pg"
  export ISOVISTA_PG_TEST_URL=jdbc:postgresql://127.0.0.1:5432/postgres
  export ISOVISTA_PG_TEST_USERNAME=postgres
  export ISOVISTA_PG_TEST_PASSWORD="$POSTGRES_PASSWORD"
  python scripts/experiments/run.py benchmarks/experiments/si-captured.yaml --output result/si-captured
)
```

YAML stores only `connection_ref`. The [collector](../../scripts/experiments/capture.py) resolves `pg_test` from the `ISOVISTA_PG_TEST_` variables above (network default `bridge`) and sends JDBC properties over stdin. Keep secrets out of YAML and comments.

Each case runs once on the database. The runner freezes plans, schedules and any version constraints in `plans/<case>/`, verifies [traces](capture-registers.md) in `captures/<case>/` and copies committed operations to `inputs/<case>.txt`. Follow `manifest.json` for paths. Four captures produce 36 checks here.

| Cases | Evidence and SI expectation |
| --- | --- |
| `repeat-rr`, `repeat-rc` | A writer commits between two reads. RR yields (0, 0), SI accepts. RC permits (0, 1), SI rejects. |
| `free-rr`, `free-rc` | Use `expected: unknown`. Both verdicts count as observations. `observed.csv` separates actual verdicts. |

A failed capture leaves affected jobs `not_scheduled`. Inspect evidence before another collection. For a PolySI rejection with a marked cycle use [offline reduction](run-history-reduction.md).

```bash
python scripts/experiments/reduce.py result/si-captured/inputs/repeat-rc.txt --image isovista:matrix --output result/reduction/repeat-rc --max-attempts 6
```

## Preview a parameter sweep

Use [the SI sweep](../../benchmarks/experiments/si-sweep.yaml) without `--output` to preview dimensions, counts and total checker deadlines offline.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml
```

Six plans × two executions × three checkers × three repeats = 108 checks. The sum of deadlines is 7 h 12 min, excluding collection and orchestration.

In the [PostgreSQL subshell](#capture-postgresql-histories-and-compare-them), try the first combination with all captures and repeats before the full sweep.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --pilot --output result/si-pilot
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --output result/si-sweep
```

Sweep `seed`, `sessions`, `txns_per_session`, `ops_per_txn`, `read_ratio`, `key_space`, `distribution` or `sampling`. Try `sweep: {read_ratio: [0.25, 0.75], key_space: [4, 12]}`. Use `benchmark.params.sampling: split` or compare `sampling: [legacy, split]` as an axis. Omission preserves legacy point IDs. Split changes the identity and operations even for equal seeds.

Inspect `matrix.json` for generated plans. `executions_per_plan` repeats the database run. `repeats` repeats the checks on each frozen history. Once `experiment/manifest.json` exists, resume with the original settings (including `--pilot` for pilots). Neither command below requires PostgreSQL.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --output result/si-sweep --resume
python scripts/experiments/analyze.py result/si-sweep/experiment
```

Sweep expectations are unknown. `by-size.csv` groups capture medians by committed size, checker, verdict, generator and database isolation. It pools other axes. Check `observed.csv` for individual points. Stage charts weight captures equally. Completion includes missing and unconfirmed cases.

## Resume and regenerate

```bash
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison --resume
python scripts/experiments/analyze.py result/si-comparison
python scripts/experiments/run.py benchmarks/experiments/si-captured.yaml --output result/si-captured --resume
python scripts/experiments/analyze.py result/si-captured
```

Use the original checkout, protocol, input files, image and engine for `--resume`. After `manifest.json` exists, no database credentials are needed. The runner retains finalized outcomes (including errors, timeouts and OOMs) and moves aside abandoned directories before retrying interrupted checks.

[analyze.py](../../scripts/experiments/analyze.py) rebuilds `analysis/` from the archive without Docker. Check `experiment.yaml`, the manifest and each job's `measurement.json`, limits and console log. Incomplete measurements, unexpected verdicts, conflicting parsed fingerprints or disagreement on identical bytes cause a nonzero runner exit. Incomplete rows remain in the report.

## Recover an interrupted capture

If `manifest.json` exists, [resume](#resume-and-regenerate). Otherwise preserve the stopped v2 worker’s archive. Recovery needs checkpoints and an empty `runs/`. For a sweep, use its `experiment/` directory. With no checkpoint index start a new archive.

```sh
python scripts/experiments/verify_delivery.py result/interrupted --recover result/recovery
```

[verify_delivery.py](../../scripts/experiments/verify_delivery.py) works offline under the archive lock. It verifies checkpoints, frozen inputs and completed evidence. Preserve the source files and generated YAML.

- `verified` → `replay.yaml` for checks without JDBC.
- `failed` or `unsealed` → `remaining.yaml` for fresh capture. Inspect `possibly_executed` in `recovery.json`. A started or failed checkpoint, capture directory or input history marks potential execution. Missing evidence cannot exclude execution. Check the original instance first, then use a fresh disposable instance.
- Run each generated file. Empty groups produce no file. Keep the output archives separate.

```sh
python scripts/experiments/run.py result/recovery/replay.yaml --output result/recovered-checks
python scripts/experiments/run.py result/recovery/remaining.yaml --output result/new-captures
```

Verify offline against the **interrupted archive**, passing one output per nonempty group in either order.

```sh
python scripts/experiments/verify_delivery.py result/interrupted --verify-recovery result/recovered-checks result/new-captures
```

The verifier reconstructs both groups and checks image ID, budget, checker schedule, frozen bytes and measurements. Identical history bytes require consistent parsed fingerprints and verdicts. `matched` counts fulfilled expectations. `unknown` counts observations without expectations. `accept` and `reject` include both.

## Verify replay and recapture

Use a complete v2 archive and its Docker image ID. Both `--prepare` and `--recover` pin history, plan, schedule and constraint files as applicable via `input_sha256`. The runner checks the original and copied bytes before executing. Keep the source archive unchanged.

```sh
python scripts/experiments/verify_delivery.py result/si-captured --prepare result/verify-configs
python scripts/experiments/run.py result/verify-configs/replay.yaml --output result/replayed
```

Replay checks archived text without JDBC. For recapture run the next `run.py` command inside the [PostgreSQL subshell](#capture-postgresql-histories-and-compare-them).

```sh
python scripts/experiments/run.py result/verify-configs/recapture.yaml --output result/recaptured
python scripts/experiments/verify_delivery.py result/si-captured --verify result/replayed result/recaptured
```

The final offline comparison requires matching resource limits and conclusive measurements. Replay requires identical input bytes, fingerprints and verdicts per checker and repeat. Recapture checks plans, isolation, constraints, schedules and controlled reads. Free histories may change. Identical bytes require identical parsed fingerprints and verdicts. Timing, graph layout and independent provenance are outside this check.

## Register behaviour coverage

For complete PostgreSQL v2 archives, [register_coverage.py](../../scripts/experiments/register_coverage.py) counts captures exhibiting each behaviour by isolation level. Checker repeats never add captures. The report rejects duplicate trace hashes. Compare similar database and driver environments.

- Committed reads distinguish initialization, own write, same-session and other-session sources. Stable and changed rereads require no intervening write to that key in the transaction. Multiple sessions writing the same key count as another behaviour.
- Retry and final abort evidence comes from complete attempt chains. The verifier walks each session in order and requires confirmed outcomes. A terminal abort must consume the recorded attempt budget. `by_sql_state` counts aborted attempts individually, including 40001 serialization failures and 40P01 deadlocks.
- Inspect `aborts` by transaction and zero-based attempt. `outstanding` identifies an unfinished request. `opposing_request` links a peer after writes to each other's requested keys. Trace lines are one-based. These client records cannot establish server lock ownership.

```sh
python scripts/experiments/register_coverage.py result/si-captured result/si-sweep/experiment
```

Use `--target` to propose untried free-running plans observed at another isolation. The first target observation in sorted archive and case order supplies image, connection reference, budget and checkers. Run the middle command in the PostgreSQL environment only if preparation found a candidate.

```sh
python scripts/experiments/register_coverage.py result/si-captured result/si-sweep/experiment --target TRANSACTION_READ_COMMITTED --prepare result/proposal
python scripts/experiments/run.py result/proposal/experiment.yaml --output result/probe
python scripts/experiments/register_coverage.py result/si-captured result/si-sweep/experiment --target TRANSACTION_READ_COMMITTED --evaluate result/probe
```

Evaluation recomputes the selection and checks configuration, plan hashes and trace freshness. Include the probe archive in the next baseline. A previously observed interleaving need not recur.

### Select new plans for coverage gaps

Alternatively generate 32 plans offline with seed 43. After [packaging the JAR](transaction-plans.md#generate-and-inspect-offline), use the same pool and baseline for preparation and evaluation. Only `run.py` needs PostgreSQL.

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/pool examples/plans/coverage.properties
python scripts/experiments/register_coverage.py result/si-captured --target TRANSACTION_READ_COMMITTED --candidates result/pool --prepare result/selection
python scripts/experiments/run.py result/selection/experiment.yaml --output result/selected-probe
python scripts/experiments/register_coverage.py result/si-captured --target TRANSACTION_READ_COMMITTED --candidates result/pool --evaluate result/selected-probe
```

`--candidates` replaces cross-isolation examples with the saved pool. The selector checks digests and metadata, skips known free-running plans and greedily covers gaps. Ties follow manifest order. Without a useful plan, preparation stops without writing an experiment.

Predictions assume commits and cover local reads, uncontested initial and same-session reads, stable rereads and shared writes. Only [`--probe-retry`](#exercise-conflicting-register-writes) adds retry candidates. Count actual gains, including unexpected ones.

### Synthesize register plans and compare schedules

[directed.py](../../scripts/experiments/directed.py) generates plans and gates offline. Run each v2 `run.py` command inside the [PostgreSQL subshell](#capture-postgresql-histories-and-compare-them).

```sh
python scripts/experiments/directed.py lost_update --paired --image isovista:matrix --output result/lost-input
python scripts/experiments/run.py result/lost-input/experiment.yaml --output result/lost
python scripts/experiments/read_changes.py result/lost --directed-pair
```

Both cases use identical plans. In serial order each session waits for the preceding session to finish. In the directed case both transactions read zero before ordered writes. The report compares schedules, isolation, versions, checker runs and changed read slots with trace lines, writer versions and commit intervals.

For write skew, compare against serializability with PostgreSQL running at repeatable read.

```sh
python scripts/experiments/directed.py write_skew --target TRANSACTION_REPEATABLE_READ --checkers PolySER SMT_SER --paired --image isovista:matrix --output result/skew-input
python scripts/experiments/run.py result/skew-input/experiment.yaml --output result/skew
python scripts/experiments/read_changes.py result/skew --directed-pair
```

| Goal | Construction and restrictions |
| --- | --- |
| `initial_read`, `stable_reread` | Read the initial value twice before the other session writes. |
| `own_write_read`, `other_session_read`, `multi_session_write` | Write and read back a version. The peer reads that committed version and writes the next version. |
| `same_session_read` | Extend the handoff with a second transaction reading its session's prior write twice. |
| `changed_reread` | Place a peer commit between two reads. Requires READ COMMITTED. SI and serializability expect rejection. |
| `lost_update` | Both transactions read the initial version and then overwrite the same key. Requires READ COMMITTED. SI and serializability expect rejection. |
| `write_skew` | Each transaction reads the other key before either writes its own. Use READ COMMITTED or REPEATABLE READ. SI expects acceptance, serializability expects rejection. |

Combine goals before the flags. Changed rereads and lost updates take precedence over write skew for the expected verdict. `--paired` needs one of those three goals and adds a serial control expecting acceptance. A rejection under a stronger specification alone does not establish a database defect.

The default is three repeats each for PolySI, SMT_SI and Viper under the SI preset budget. Verification regenerates the recipe and checks operations, waits, reads and projection. A rollback invalidates the schedule.

#### Break a write-skew ring

`--sessions N` accepts 2–64 (default 2). Budget one JDBC connection per session plus setup, and allow for the ten-second gate timeout. In a ring each transaction reads its predecessor’s key before the owner writes it, wrapping from 1 to N.

```sh
python scripts/experiments/directed.py write_skew --sessions 3 --break-ring --target TRANSACTION_REPEATABLE_READ --checkers PolySER SMT_SER --image isovista:matrix --output result/ring-input
python scripts/experiments/run.py result/ring-input/experiment.yaml --output result/ring
python scripts/experiments/read_changes.py result/ring --directed-pair
```

`--break-ring` takes write skew alone and creates N+2 captures. In each `cut-i`, the successor waits for writer i's commit. The report requires exactly one read change from zero to that writer's version. This three-session example schedules 30 checks including full-ring and serial controls.

[cross_spec.py](../../scripts/experiments/cross_spec.py) pins the same frozen histories, image, budget and repeats for checks under the other specification. Replay needs Docker alone.

```sh
python scripts/experiments/cross_spec.py result/ring --prepare result/ring-si.yaml
python scripts/experiments/run.py result/ring-si.yaml --output result/ring-si
python scripts/experiments/cross_spec.py result/ring --verify result/ring-si
```

### Compile a dependency graph

Use [the diamond](../../examples/plans/graph-diamond.json) or [two intersecting cycles](../../examples/plans/graph-split.json). Choose 2–16 sessions numbered from 1 with one transaction each and 1–128 distinct edges without self loops. `["RW",1,2]` means T1 reads zero before T2 replaces it. `["WR",2,1]` means T1 reads T2's version. Each sorted edge has a register. An extra constant anchors snapshots and gates.

```sh
python scripts/experiments/dependency_graph.py examples/plans/graph-diamond.json --target TRANSACTION_REPEATABLE_READ --flips --image isovista:matrix --repeats 1 --output result/diamond-input
python scripts/experiments/run.py result/diamond-input/experiment.yaml --output result/diamond
python scripts/experiments/cross_spec.py result/diamond --prepare result/diamond-si.yaml
python scripts/experiments/run.py result/diamond-si.yaml --output result/diamond-si
python scripts/experiments/graph_report.py result/diamond --cross result/diamond-si --html result/diamond.html
```

[graph_report.py](../../scripts/experiments/graph_report.py) verifies both archives and prints JSON. Omit `--cross` for a single archive or `--html` to avoid Graphviz. The desktop report marks cycles, witnesses or feasible orders, trace lines and untested predictions. The split example requires RC. Defaults are PolySER and SMT_SER with three repeats.

[dependency_graph.py](../../scripts/experiments/dependency_graph.py) orders statement reads and commit blocks at RC. At RR, RW requires the reader's snapshot before the writer's commit. WR requires the writer's commit before the reader's snapshot. Cycles in these constraints preclude SI for the single-writer model. Transaction cycles preclude serializability.

The serial control minimizes changed edge reads across serial orders using subset dynamic programming. `--flips` tries changing one edge at a time and lists infeasible schedules for the same operation order. Another cycle may remain.

#### Rebuild from a committed history

```sh
python scripts/experiments/graph_source.py result/diamond/inputs/directed.txt result/source
python scripts/experiments/dependency_graph.py result/source/graph.json --image isovista:matrix --output result/rebuilt-input
python scripts/experiments/run.py result/rebuilt-input/experiment.yaml --output result/rebuilt
python scripts/experiments/graph_source.py result/diamond/inputs/directed.txt result/source --verify result/rebuilt
```

[graph_source.py](../../scripts/experiments/graph_source.py) requires zero initialization, one transaction per nonzero session, at most one business write per key and distinct dependency rows. The report records the source hash, original IDs and line numbers. Verification compares the normalized typed graph. Key names, operation order and bytes can differ.

### Solve version and session orders

Use [the multi-writer skew example](../../examples/plans/version-skew.json) with the disposable PostgreSQL setup above. Start from the repository root with new output paths.

```sh
python scripts/experiments/version_experiment.py examples/plans/version-skew.json --target TRANSACTION_REPEATABLE_READ --orders 4 --repeats 1 --image isovista:matrix --output result/versions-input
python scripts/experiments/run.py result/versions-input/experiment.yaml --output result/versions
python scripts/experiments/cross_spec.py result/versions --prepare result/versions-si.yaml
python scripts/experiments/run.py result/versions-si.yaml --output result/versions-si
python scripts/experiments/graph_report.py result/versions --cross result/versions-si --html result/versions.html
```

| JSON field | Meaning |
| --- | --- |
| `sessions` | Each row lists one session's transactions in execution order. Use at least two nonempty rows, with IDs 1 through N in row order and N at most 16. |
| `writers` | The first row lists the writers of K1, the second those of K2 and so on. List each writer once. By default it writes the key once. Write values count up per key in plan traversal order, independent of commit time. |
| `reads` | Each row is `[reader, key, source transaction]`. Zero denotes the initial value. A transaction performs its reads in the listed order before writing. |
| `ww` | Each row is `[key, earlier writer, later writer]`. These constraints are partial and apply to collection. Use `[]` to leave the version order open. |

[version_order.py](../../scripts/experiments/version_order.py) allows 1–64 keys and 1–128 external reads. It enumerates up to 4,096 combinations before filtering. Larger spaces use [shared writer constraints](#variable-sessions-and-repeated-writes). Session order (SO) places each commit before that session’s next transaction. WW connects successive writers. WR connects sources to readers. RW orders readers before the next external overwrite. At RR each previous conflicting writer must commit before the next writer’s snapshot.

`--orders` selects up to 64 feasible orders (default 1) for the same plan and sources. The serial control minimizes changed reads subject to SO and the first selected WW chains. This conditional minimum can differ for another chain. Each capture pins its plan, schedule and constraints.

Diagrams show measured chains. Checker inputs omit measured commit order, so predictions search again without collection-only WW constraints. See [an alternative order](../../examples/plans/version-alternate.json) and [a lost update](../../examples/plans/version-lost.json) under RC. A rejection requires excluding all feasible orders.

For an SO comparison collect [two sessions](../../examples/plans/version-session.json) and [four independent sessions](../../examples/plans/version-independent.json) at RC with identical budgets and checkers. `python scripts/experiments/version_report.py result/two result/four` checks that operations, values, transaction IDs, measured WW chains, environment and checker settings match.

To rebuild a graph from text, run `python scripts/experiments/graph_source.py result/versions/inputs/directed.txt result/extracted --versioned`. Feed `result/extracted/graph.json` to `version_experiment.py`, collect and repeat extraction with `--verify result/new-capture`. Verification preserves normalized sessions, writer sets, read sources and local operations. Numeric versions cannot establish commit order. Unsupported inputs include in-session interleaving, external reads after writes, stale local reads, external reads of intermediate writes and nonzero initialization.

#### Variable sessions and repeated writes

For the `directed/v2` loader, substitute these inputs in the preceding workflow. The examples request two RR orders and six RC orders, respectively, plus a serial control each.

```sh
python scripts/experiments/version_experiment.py examples/plans/version-ragged.json --target TRANSACTION_REPEATABLE_READ --orders 2 --repeats 1 --image isovista:matrix --output result/ragged-input
python scripts/experiments/version_experiment.py examples/plans/version-shared.json --orders 6 --repeats 1 --image isovista:matrix --output result/shared-input
```

[Ragged sessions](../../examples/plans/version-ragged.json) use unequal transaction counts. After external reads, an optional `tail` lists up to 256 writes and local reads. `[1,2]` writes key 2 in T1 and `[1,-2]` reads the latest local value. Include every declared write. Only the final write per key and transaction participates in external WR and WW dependencies. Two anchor reads supply snapshot and gate positions without padding transactions.

[Shared writers](../../examples/plans/version-shared.json) use three writers across sixteen keys (6¹⁶ raw order combinations). The search orders each writer pair once across shared keys, propagates transitivity and prunes cycles. Exhausting 100,000 nodes in a search gives no verdict. After the 65th feasible order a large capture search stops with `feasible_orders=null`, `feasible_lower_bound=65` and `exhaustive=false`.

### Run an adaptive coverage campaign

Choose a complete v2 baseline containing the target isolation. Each round adds at most one PostgreSQL capture with the same image, connection, checkers, budget and repeats. With three checkers and three repeats the example adds at most 45 checks. Retry limits remain unchanged.

```sh
python scripts/experiments/coverage_campaign.py result/si-captured --target TRANSACTION_READ_COMMITTED --rounds 5 --probe-retry --output result/campaign
python scripts/experiments/coverage_campaign.py result/si-captured --target TRANSACTION_READ_COMMITTED --rounds 5 --probe-retry --verify result/campaign
```

Add `--directed` to both commands to synthesize missing supported read/write behaviours first. Set the same `--directed-sessions N` for collection and verification. Changed rereads remain open outside RC. Retry exploration still requires `--probe-retry` and an unscheduled plan.

The [campaign](../../scripts/experiments/coverage_campaign.py) selects the first applicable fallback after directed synthesis.

| Missing behaviour | Next capture |
| --- | --- |
| Initial or own-write read, RC cross-session read, RC changed reread or other levels’ stable reread | Run the repeat-read control. |
| Multiple writing sessions under RC | Run the serial-update control. |
| Same-session reads, stable rereads or multiple writing sessions | Generate 32 plans with two sessions, two transactions each, four operations per transaction and four keys. Select an untried plan with the largest predicted gain. |
| Retry with `--probe-retry` enabled | Generate 32 plans with two sessions, one transaction each, eight operations and two keys. Look for opposite first-write orders. A retry is counted only if recorded. |

Generated batches use legacy uniform sampling, read ratio 0.5 and seed `--seed` (default 43) plus round number minus one. Count observed gains only. The controller never forces terminal aborts.

Read `coverage.json` for counts, gaps and the stop reason. `round_limit` means budget exhausted, `no_candidate` means no eligible plan, `no_supported_gap` means no applicable strategy and `complete` means all nine behaviours were observed.

Verification recomputes decisions offline. Preserve the baseline, paths, controls and pools. After a failure keep the evidence and use [interrupted capture recovery](#recover-an-interrupted-capture) on that round’s `experiment/` directory when applicable.

## Locate changed reads

Compare repeated **database executions** in one version 2 archive. Use a sweep with at least two executions per plan. For comparisons across archives, the [reproduction report](run-history-reduction.md#compare-marked-cycles) includes the same `read_changes` entries.

```sh
python scripts/experiments/read_changes.py result/si-sweep/experiment
```

[read_changes.py](../../scripts/experiments/read_changes.py) groups by plan hash, isolation, database and driver versions and schedule hash. It compares each case with the lexicographically first in its group, including equal histories. A byte difference can also reflect writes or outcomes.

Follow session, transaction, operation, key and one-based `trace.jsonl` lines for the final committed attempt. Null means no read on that side. Nonzero versions identify writers, zero denotes initialization.

Compare commit request and acknowledgement intervals within one trace only. Client times can overlap and do not establish server commit instants or snapshot boundaries. A changed read alone cannot establish a violation.

## Compare updates with a shared predecessor

Build the current image and use the disposable PostgreSQL connection above. Both READ COMMITTED cases use the same frozen two-session plan. Only the schedule changes.

```sh
python scripts/experiments/run.py benchmarks/experiments/si-shared-update.yaml --output result/shared-update
python scripts/experiments/register_coverage.py result/shared-update
```

In `shared-read` both transactions read zero before T1 commits version 1 and T2 commits version 2. SI expects rejection. In `serial-update` T2 waits for T1 and reads 1. SI expects acceptance. Retries invalidate either schedule.

The example is history 21 from the following batch. Compare the generated point-1-history-21.json byte for byte with examples/plans/shared-update.json.

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/shared-pool examples/plans/shared-update.properties
```

`workload.sampling=split` selects general/v2, mixing separate session and purpose seeds to avoid correlated early draws in short general/v1 workloads. Omit it to preserve legacy bytes and identity.

## Exercise conflicting register writes

With a disposable PostgreSQL server and the four connection variables above, run the two free-running plans three times each. This workload can produce deadlocks and retries. Each capture runs three SI checkers once.

```sh
python scripts/experiments/run.py benchmarks/experiments/si-write-conflicts.yaml --output result/write-conflicts
python scripts/experiments/register_coverage.py result/write-conflicts
python scripts/experiments/read_changes.py result/write-conflicts
```

For a missing retry use `--probe-retry` with `--candidates` in preparation and evaluation. Opposite first-write orders identify contention opportunities. Only recorded retries count.

Seed 43 yielded two useful plans among 64. Plan 17 first writes the keys in opposite orders. Plan 42 uses the same order. Other operations differ too. Neither plan has scheduled waits or an expected verdict.

For retries inspect SQLSTATE, rollback and the next attempt in `trace.jsonl`. For lost updates inspect `shared_predecessors`, where committed writers from distinct sessions read a common version before their own first write to a key. Line numbers point to the last matching read in `history.txt`. The diagnostic leaves the nine coverage categories unchanged.

In the [lost-update fixture](../../benchmarks/regression/si-lost-update/history.txt), the SMT_SI adapter can reject before native solving. If two transactions read versions from the same source and each overwrites a key read by the other, neither could have finished before the other began. A shared write key then prevents both from committing under SI. Without that shared key, write skew can be legal.

## Enumerate small SI histories

[si_cases.py](../../scripts/experiments/si_cases.py) enumerates independent begin and commit events without a database or solver. Each writer has a session, reads an initialization sentinel on key 3, and writes a nonempty subset of keys 1 and 2. Only the two-writer family allows no reads on the variable keys.

Each transaction takes its snapshot at begin. Writers sharing a key cannot overlap in this all-committed model. `oracle.json` records a possible schedule for each observable result. Its schedules are separate from JDBC wait rules.

Without `--cases` the tool streams JSON Lines for the selected writer count. The zero-based cases below select a serial chain and a conflict corresponding to the [nine-operation fixture](../../benchmarks/regression/si-write-chain/history.txt) after removing the sentinel.

```sh
python scripts/experiments/si_cases.py --writers 3 --cases 5 200 --prepare result/si-pair --image isovista:matrix
python scripts/experiments/run.py result/si-pair/experiment.yaml --output result/si-pair-check
```

Add `--append-writers 12` to the first command for 16 transactions per case including initialization. Each extra writer reads the sentinel and writes a fresh version of key 1. A serial suffix preserves valid histories. Earlier reads never depend on the suffix, so deleting it preserves the original observations.

### How SMT_SI confirms a register acceptance

This confirmation applies only to register histories accepted by native SMT_SI. Every read must identify a unique write, including explicit initial versions. Transaction zero receives no implicit priority.

1. [SnapshotOrder](../../src/main/java/checker/VeriStrong_SI/SnapshotOrder.java) groups sessions connected by shared keys. For at most eight transactions including initialization it enumerates commit orders. A snapshot must include the session predecessor, all external sources and earlier conflicting writers.
2. [SnapshotEvents](../../src/main/java/checker/VeriStrong_SI/SnapshotEvents.java) models larger groups with begin and commit events. Conflicting writers cannot overlap. A competing writer must commit before the observed source or after the reader begins.
3. [EventOrder](../../src/main/java/checker/VeriStrong_SI/EventOrder.java) tries a topological order, forces choices using reachability and branches when necessary. One infeasible group rules out the whole history.

Compare the [accepted chain](../../benchmarks/regression/si-long-accept/history.txt) with the [rejected chain](../../benchmarks/regression/si-long-reject/history.txt). In the first, T8 and T9 can start after T7 and overlap. The extra write by T9 in the second forces T9 to finish before T8 starts, hiding the version of key 1 that T8 must read from T7.

An update reading its own key's predecessor must follow that source directly among writers. Distinct updates claiming one predecessor, conflicting predecessors or a cycle of these links make the history impossible. The adapter groups linked writers into ordered segments and checks disjointness and tail-read visibility per pass. Shared reader barriers summarize multiple readers of one tail version.

| Per-group bounds | Evidence |
| --- | --- |
| Up to 2,048 transactions and 8,192 events | Search up to 512 topological passes, depth 64. Events include barriers. |
| Beyond either limit, up to 16,384 transactions and 65,536 events | One pass without reachability. A required cycle disproves feasibility. A fully valid order witnesses feasibility. An invalid candidate leaves other orders open. |
| Beyond those limits or inconclusive | Log the incomplete check, look for a session revisiting an earlier version and try smaller projections. |

Projection drops read-only observers, [unobserved blind writes](../../benchmarks/regression/si-write-chain-blind/history.txt), unobserved writers reading only single-writer keys and finally other unobserved writers, regrouping after reductions. A rejected projection rules out the full history. If no contradiction is found, native acceptance stands and can still miss violations.

## Measure PolySI composition memory

This pair exercises two long update segments on one key. T208 reads T207’s version. T209 reads T206’s version of key 2. The extra write in the rejection forces T209 before T208, hiding T207’s version.

Use the `isovista:matrix` image from the start of this guide. Run the snippet at the repository root with a fresh output directory.

```python
from pathlib import Path

out = Path("result/poly-memory")
out.mkdir(parents=True, exist_ok=False)
for verdict in ("accept", "reject"):
    ops = ["w(1,0,0,0)", "w(2,0,0,0)", "w(3,0,0,0)", "r(1,0,201,201)"]
    for i in range(1, 201):
        key, value = (1, 0) if i == 101 else (3, 0 if i == 1 else 999 + i)
        ops += [f"r({key},{value},{i},{i})", f"w(3,{1000+i},{i},{i})"]
    ops += ["r(3,1200,201,201)", "w(3,1,201,201)"]
    for i in range(202, 207):
        ops += [f"r(3,{i-201},{i},{i})", f"w(3,{i-200},{i},{i})"]
    ops += ["w(2,6,206,206)", "r(1,0,207,207)", "r(3,6,207,207)", "w(1,7,207,207)",
            "r(1,7,208,208)", "w(2,8,208,208)", "r(2,6,209,209)", "w(1,9,209,209)"]
    if verdict == "reject":
        ops.append("w(2,9,209,209)")
    (out / f"{verdict}.txt").write_bytes(("\r\n".join(ops) + "\r\n").encode("ascii"))
(out / "experiment.yaml").write_text('''schema_version: 1
image: isovista:matrix
budget: {timeout_ms: 240000, memory_mib: 2048, cpus: 1}
repeats: 1
checkers: [PolySI]
cases:
  - id: segment-accept
    history: result/poly-memory/accept.txt
    expected: accept
  - id: segment-reject
    history: result/poly-memory/reject.txt
    expected: reject
''', encoding="ascii")
```

Run `python scripts/experiments/run.py result/poly-memory/experiment.yaml --output result/poly-memory-check`. Check verdicts, fingerprints, image ID and limits before comparing peaks. This diagnostic uses one run per input. Increase repeats for performance studies.

[Composition](../../src/main/java/checker/PolySI/verifier/Composition.java) shares identical destination sets in windows of 16 targets. A private intermediate node represents a shared block. Single-source or single-target blocks use direct edges. The logged A union C count includes physical edges to intermediate nodes. Compare aggregate generation times across the move to `SI_SOLVER_GEN_MONO_GRAPH`.

For an interleaved comparison of two compatible shaded JARs on Linux, [bench_polysi_matrix.py](../../scripts/experiments/bench_polysi_matrix.py) records matrix, warmed checker and optional fresh-JVM samples. Use JDK 11 and the native checker libraries. Set `BASE_JAR` to a saved baseline and package the candidate first.

```sh
python scripts/experiments/bench_polysi_matrix.py --base-jar "$BASE_JAR" --cand-jar target/DBTest-1.0-SNAPSHOT-shaded.jar --pairs 12 --warmups 2 --cold-rounds 3 --out result/polysi-matrix.json
```
