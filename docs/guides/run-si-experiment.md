# Reproduce SI and serializability comparisons

Run from the repository root with Python 3.10 or newer and a local Linux Docker engine. The Docker engine must expose CPU quota, memory and swap cgroup controls. Use an isolated machine or run during a quiet period when collecting thesis measurements.

```bash
python -m pip install -r scripts/experiments/requirements.txt
docker build --build-arg "ISOVISTA_COMMIT=$(git rev-parse HEAD)" -t isovista:matrix .
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison
```

The example runs PolySI, SMT_SI and Viper on the same two text histories. It schedules three repeats per checker and history. The defaults allocate one CPU quota, 2 GiB cgroup memory with zero swap, and a 240-second deadline per container. This is a serial comparison of imported RW-register histories. Case IDs identify the fixtures, and measured transaction counts describe their sizes.

The runner snapshots each input and pins the Docker image by ID. It creates a fresh container and JVM for each check and records the limits read from the container's cgroup. If a run exceeds its wall budget, Docker stops the whole container. Docker OOM signals and cgroup OOM kills are recorded separately. The wall metric includes process startup, loading, verification and archiving. The kernel cgroup memory peak covers Java, checker subprocesses and cgroup-charged caches. On forced shutdown the terminal peak may be unavailable. Checker durations and individually reported phase timings are retained separately.

## Measure Viper tail latency

The [Viper preset](../../benchmarks/experiments/viper-tail.yaml) alternates a small positive control and the Dgraph rejection fixture for five rounds. Each run gets a fresh container, one CPU quota, 2 GiB of memory, zero swap and a 240 s wall deadline. The Dgraph input is an archived history. No database server runs during the comparison.

```bash
docker tag isovista:matrix isovista:viper-tail
python scripts/experiments/run.py benchmarks/experiments/viper-tail.yaml --output result/viper-tail
python scripts/experiments/analyze.py result/viper-tail
```

Read `analysis/report.md` alongside `measurements.csv` and `stages.csv` in the same directory. In mixed experiments, the phase table and `stages.csv` include verified observations with unknown expectations, grouped in the table by actual verdict. Timing plots for known cases use only checks that match their expected verdicts. Rebuilding the report requires only the archive. An incomplete experiment returns a nonzero exit code and retains its recorded outcomes.

| Metric | Interpretation |
| --- | --- |
| `wall_ms` | Elapsed time from container start through exit, including startup and archiving. |
| `checker_ms` | Java checker duration. Viper includes history conversion and the Python subprocess. |
| `cpu_ms` | CPU consumed across the container through the post-Java sample. Read from cgroup v2 `usage_usec` or v1 `cpuacct.usage`. Multiple cores can accumulate more CPU time than elapsed time. |
| `peak_cgroup_bytes` | Whole-container peak, including children and charged caches. |

The CLI profile CSV serves a different purpose. Its `memory(KB)` column uses 1024-byte units. Each checker window retains the largest observed sample from JVM heap use at timer boundaries or the individual Viper or Elle process RSS reported by its monitor. Nested stages also contribute to their parent. For repeated checks at the same sweep point the column takes the maximum across checks, while time is averaged. The column order is unchanged. Older archives can contain only the last check's value and can reflect interference from other timers.

JVM heap readings include other threads. Native allocations and an isolated JNI worker's heap are outside this measurement. The separate `runtime_info.csv` timeline samples the JVM heap plus registered child RSS. Use independent containers and `peak_cgroup_bytes` to compare whole jobs.

For known cases, `summary.csv` computes statistics on expected verdicts with verified limits and consistent parsed histories. It also counts timeouts separately. Check every outcome before comparing timings. A timeout is censored and can hide a longer tail. Missing counters, including CPU in older archives or after forced termination, remain blank. Each metric has its own `_count`. The nearest-rank P95 is the value at one-based rank `ceil(0.95 * count)`. With five samples this is the maximum, so use more repeats to estimate a population percentile.

Viper algorithm 6 accumulates time across bounded passes. `Solving` measures MonoSAT's `Solve()` calls and `Encoding` measures constraint encoding. The per-pass times in `console.log` include these phases. Adding the two sets of timings would double-count work. Compare individual runs before attributing variability to a phase.

### Compare Viper input order

To repeat the same hash ordering on trusted fixtures, copy the preset and set the optional top-level field `viper_hash_seed`. The following commands keep the original baseline and use a separate archive.

```bash
python -c "from pathlib import Path; p=Path('result/viper-seeded.yaml'); p.parent.mkdir(exist_ok=True); p.open('x').write(Path('benchmarks/experiments/viper-tail.yaml').read_text() + '\nviper_hash_seed: 1\n')"
python scripts/experiments/run.py result/viper-seeded.yaml --output result/viper-seeded
```

Use an integer from 1 through 4294967295 and include Viper in `checkers`. Only Viper job containers receive the override. The driver checks `PYTHONHASHSEED` before starting Java and records it in `limits.txt`. Offline analysis checks completed runs against the frozen config and manifest. A blank `viper_hash_seed` in `measurements.csv` means no override was recorded. Omitting the option preserves the image default.

Viper iterates Python sets containing edge types. Their order can affect the topological ranking used for pruning as well as the order of edges passed to MonoSAT. A fixed Python hash seed can stabilize this order within the same image. It does not set a MonoSAT seed or guarantee faster checks. Choose the seed before collecting data, compare verdicts and report both median and P95 alongside the baseline. Keep the same image ID, history hashes, budget and repeat count across the two archives.

## Check sparse transaction IDs

For the sparse-ID regression, run the two native checkers in the built image.

```bash
docker run --rm --network none --entrypoint java isovista:matrix -cp DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only sparse
```

The original native SMT_SI process accepted the dense positive fixture and aborted on an equivalent fixture with transaction IDs 0, 1, 8, 9, 10 and 11. SMT_SER accepted both on that probe. The Java native adapter now compacts increasing text transaction IDs before serialization. Original IDs remain in the record, history hash and counterexample. Existing checks for the first ID and within-session order still apply.

## Compare serializability checkers

The [SER example](../../benchmarks/experiments/ser-comparison.yaml) checks the same two text fixtures with SMT_SER and PolySER. Use an image built with the [shared catalog](../../src/main/resources/isovista-checkers.json). The example uses a separate tag so earlier SI images remain available.

```bash
docker build --build-arg "ISOVISTA_COMMIT=$(git rev-parse HEAD)" -t isovista:ser .
docker run --rm --network none --entrypoint java isovista:ser -jar DBTest-1.0-SNAPSHOT-shaded.jar --list-checkers
python scripts/experiments/run.py benchmarks/experiments/ser-comparison.yaml --output result/ser-comparison
python scripts/experiments/analyze.py result/ser-comparison
```

Both adapters verify serializability. PolySER wraps the Java SER verifier and SMT_SER uses the native verifier. Use committed register histories with identifiable source writes and distinct write values per key. This example measures two implementations on one positive and one negative fixture. It cannot establish equivalence on all inputs.

Version 1 and Version 2 capture and sweep configurations both accept a group of compatible SI (`PolySI`, `SMT_SI`, `Viper`) or SER (`PolySER`, `SMT_SER`) implementations. The runner refuses mixed specifications before Docker starts. Use [ser-captured.yaml](../../benchmarks/experiments/ser-captured.yaml) to capture PostgreSQL histories across `TRANSACTION_SERIALIZATION`, `TRANSACTION_REPEATABLE_READ` (including the controlled [write-skew witness](../../examples/plans/write-skew.json)), and `TRANSACTION_READ_COMMITTED`, and [ser-sweep.yaml](../../benchmarks/experiments/ser-sweep.yaml) to preview or run a PostgreSQL `SERIALIZABLE` sweep with `PolySER` and `SMT_SER`. Resume requires the original runner and protocol. For experiments made before a protocol change, use the original checkout for resume or regenerate reports offline with the current analyzer.

## Capture PostgreSQL histories and compare them

The [capture configuration](../../benchmarks/experiments/si-captured.yaml) requires the image built above. Use a disposable PostgreSQL 16 database with schema and table creation and deletion privileges. The Bash example starts a private database without publishing a port. Only the collectors share its network namespace. Each checker runs with networking disabled.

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

The YAML contains only a connection reference. For `pg_test`, the runner reads the four variables prefixed with `ISOVISTA_PG_TEST_` above. The network defaults to `bridge`. Keep credentials and connection details out of the YAML, including comments. The runner feeds JDBC properties to the disposable Java collector over stdin and archives selected evidence. See the [capture contract](capture-registers.md) for transaction outcomes and trace fields.

Each case runs once. The runner freezes the plans and schedules in `plans/<case>/`, checks the JDBC isolation and final attempts in `captures/<case>/`, then copies the committed projection to `inputs/<case>.txt`. Use the paths in `manifest.json` for this archive. The collector's own `plan_file` is relative to its temporary Java run. The four cases produce 36 checks with the default three repeats and three implementations.

| Cases | Evidence and SI expectation |
| --- | --- |
| `repeat-rr`, `repeat-rc` | The supplied schedule requires the writer to commit between two reads of the same key. The runner verifies trace order and values before scheduling checks. Repeatable read yields (0, 0) and should pass SI. Read committed yields (0, 1) and should fail SI. PostgreSQL permits this change at read committed. |
| `free-rr`, `free-rc` | Free interleaving requires `expected: unknown`. Both verdicts count as completed observations. The report lists disagreements on a frozen input and groups timings by actual verdict in `observed.csv`. These cases are excluded from the known-case match rate and curves. |

A failed capture or unconfirmed interleaving leaves a `not_scheduled` row for every affected job. Inspect the capture evidence and start a fresh archive for another collection. For a PolySI rejection with a marked directed cycle, pass the frozen file to [offline reduction](run-history-reduction.md).

```bash
python scripts/experiments/reduce.py result/si-captured/inputs/repeat-rc.txt --image isovista:matrix --output result/reduction/repeat-rc --max-attempts 6
```

## Preview a parameter sweep

Set `benchmark.params.sampling: split` for general/v2, or add `sampling: [legacy, split]` under `sweep` to compare the two generators. Omission and legacy produce the original point IDs. A split point has its own ID. A matching numeric seed does not produce identical operations across versions. Compare results by point in matrix.json. Before any database work the runner checks the returned generator and parameters, including when resuming. An older image that silently ignores split fails this check.

Run [the example](../../benchmarks/experiments/si-sweep.yaml) through `sweep.py`. Without `--output`, it validates the dimensions and reports the points, plan count, capture count, checks and sum of checker deadlines in milliseconds. Preview needs neither Docker nor credentials.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml
```

The example uses two sessions, 2, 4 or 8 transactions per session and seeds 42 and 43. Each of the six plans is collected twice. Three implementations check each frozen history three times for 108 measurements. At 240 seconds each, the sum of check deadlines is 7 hours 12 minutes. Add collection and orchestration time separately. This small grid exercises the protocol. It cannot establish scalability.

Run the following commands with the same PostgreSQL setup as above. Use a fresh directory under the checkout for each experiment. The pilot runs the first parameter combination with all of its independent captures and repeats. Review the pilot before launching the full sweep.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --pilot --output result/si-pilot
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --output result/si-sweep
```

The `sweep` lists override the benchmark defaults once. Use any combination of `seed`, `sessions`, `txns_per_session`, `ops_per_txn`, `read_ratio`, `key_space` and `distribution`. Empty lists, duplicate combinations and unknown axes fail before generation. For a two-axis check, replace the sweep with `sweep: {read_ratio: [0.25, 0.75], key_space: [4, 12]}`. The current generator saves one Java plan per combination. `executions_per_plan` controls independent database executions. `repeats` only repeats checking.

The output holds the original `sweep.yaml`, per-point Java inputs and plans, `matrix.json` with their identities, and the expanded capture configuration. The nested `experiment/` is a standard frozen archive. Once its manifest exists, resume with the same flags, files, script, image and engine. Keep `--pilot` for a pilot archive. No live database is required for either command below.

```bash
python scripts/experiments/sweep.py benchmarks/experiments/si-sweep.yaml --output result/si-sweep --resume
python scripts/experiments/analyze.py result/si-sweep/experiment
```

All sweep verdicts are observations. Each scatter point is the median for one capture, checker and verdict, positioned by the actual number of committed business transactions. `by-size.csv` gives the count, median and range of capture medians for each size, checker, verdict, generator and database isolation. It pools all other dimensions. Use observed.csv to locate individual plans and parameters. The stage chart averages eligible runs within a capture and then gives each capture equal weight at the same size, checker, verdict, generator and isolation. The timeline uses recorded Java start and end times. The completion chart uses every scheduled check, including missing and unconfirmed cases. Use `measurements.csv` for requested sizes, seeds, capture IDs, timings and individual outcomes.

## Resume and regenerate

```bash
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison --resume
python scripts/experiments/analyze.py result/si-comparison
python scripts/experiments/run.py benchmarks/experiments/si-captured.yaml --output result/si-captured --resume
python scripts/experiments/analyze.py result/si-captured
```

Resume checks the configuration, runner, original plan files, input hashes, image and execution environment. After the manifest has been written, capture runs resume without the database or credentials. For an interruption before the manifest, see the checkpoint procedure below. Older archives can be analyzed offline. Resume skips finalized measurements and retains abandoned directories before retrying an interrupted check. A finalized timeout, OOM or error remains evidence. The runner returns a nonzero status for incomplete measurements, known-case mismatches, conflicting parsed fingerprints or differing verdicts on identical input bytes. Analysis still generates the report, including incomplete and divergent rows.

The archive holds `experiment.yaml`, `manifest.json`, the snapshotted inputs and separate run directories. Each scheduled measurement has a console log, a cgroup record and a normalized `measurement.json`. Completed Java runs attach the original CLI archive. The `analysis/` directory has Markdown, per-run and aggregate CSVs, plus SVG wall-time, memory and phase charts. The analysis reads only the archive and can run with Docker stopped. It excludes missing and nonconclusive measurements from performance aggregates, displays them in the verdict table, and records missing peaks and overlapping phases. Generated archives belong under ignored `result/`.

## Recover an interrupted capture

Both `--prepare` and `--recover` pin the original bytes in the generated YAML under `input_sha256`, keyed by case ID and file type. A replay pins the history. A fresh collection pins the plan and any schedule. The runner checks the files when loading the configuration and again after copying the whole batch, before launching any collector or checker. Offline analysis checks the archived copies. If a digest differs, restore the original file or prepare a new experiment for the changed input. Older YAML without this optional field still runs without these extra checks. Keep the generated YAML itself unchanged.

During a version 2 capture, the runner freezes the plans and schedules, records hashes and the resolved image ID, then writes a started checkpoint before launching each collector. The final checkpoint atomically replaces that record after the evidence is saved. If the worker exits before manifest.json exists, preserve its directory. Once the worker stops, use a separate new output directory. For a sweep, point at its experiment subdirectory.

```sh
python scripts/experiments/verify_delivery.py result/interrupted --recover result/recovery
```

Recovery runs offline under the archive lock. It requires checkpoints and an empty runs directory. It verifies the configuration, frozen plans, schedules, completed evidence and input hashes. Changed evidence fails verification. The new recovery.json records each case. The generated configurations reference the original frozen files by absolute path. Keep those files in place.

* `verified` cases go into replay.yaml for checking without JDBC.
* `failed` and `unsealed` cases go into remaining.yaml. Unsealed means no completed checkpoint. Check `possibly_executed` in recovery.json. A started or failed checkpoint, a capture directory or a saved input history all trigger this warning. A started record alone does not confirm execution. Older archives may lack that record. Missing evidence cannot prove that no database operation ran. Even a complete capture.json can appear after the worker exits. Check the original instance and use a fresh disposable instance for this new collection.
* Empty groups produce no YAML. Run only the files present. The two outputs remain separate experiments and do not turn the interrupted archive into a completed run.

```sh
python scripts/experiments/run.py result/recovery/replay.yaml --output result/recovered-checks
python scripts/experiments/run.py result/recovery/remaining.yaml --output result/new-captures
```

After the new runs finish, verify their result directories offline against the **interrupted archive**. Supply one directory for each nonempty group, in either order. Omit the directory for a group that produced no YAML.

```sh
python scripts/experiments/verify_delivery.py result/interrupted --verify-recovery result/recovered-checks result/new-captures
```

The verifier rebuilds the groups from the original checkpoints. It checks replay history bytes, recapture plans and schedules, database type and isolation, image ID, checker selection, repeats, limits and measurements. A new database run may observe different values. Identical history bytes must have consistent parsed fingerprints and verdicts across both groups. Missing, extra, duplicate or incomplete groups fail verification.

The JSON summary reports case IDs and check counts per group. `matched` counts checks that met a known expectation. `unknown` counts observations without an expected verdict. `accept` and `reject` include both categories. The interrupted run had no checker results to compare against. Keep the two result archives separate.

If a manifest exists, use the normal resume procedure. Without a checkpoint index, start a new archive.

## Verify replay and recapture

Start with a completed version 2 PostgreSQL archive. Use the same Docker engine with the recorded image ID still available. Run these commands from the repository root, with new output directories. The preparation step checks the archive and writes two configurations using the frozen files instead of the current checkout's examples. Keep the source archive in place.

```sh
python scripts/experiments/verify_delivery.py result/si-captured --prepare result/verify-configs
python scripts/experiments/run.py result/verify-configs/replay.yaml --output result/replayed
```

The replay uses the archived text inputs without a database. For recapture, start a fresh disposable PostgreSQL server and export the four connection variables as in the capture example above. Run the following commands inside that environment before removing the server.

```sh
python scripts/experiments/run.py result/verify-configs/recapture.yaml --output result/recaptured
python scripts/experiments/verify_delivery.py result/si-captured --verify result/replayed result/recaptured
```

The last command works offline. It rechecks measurements, resource limits, hashes, JDBC traces, plans and schedules. Missing or inconclusive checks fail verification. Replay requires identical source bytes, parsed fingerprints and verdicts per checker and repeat. Recapture compares plan and isolation, verifies controlled reads and reports histories that changed. A new interleaving can change a free-running history. When input bytes match, the parsed fingerprints and verdicts must match too. Timing and graph layout are not compared. Verification checks consistency and cannot independently establish how a supplied archive was produced.

## Register behaviour coverage

Before counting retries, delivery verification walks each session in plan order. Every attempt must start with a begin record, match the planned requests and responses up to any failure, and end with a confirmed commit or rollback. A failed request can lack a response. Sessions may interleave. Extra transaction records, missing rollback evidence and attempts beyond the recorded limit invalidate the capture. A terminal register abort must consume the recorded attempt budget.

Each isolation group reports aborted attempts in `by_sql_state`, split between retries and final aborts. The code belongs to the failed attempt that preceded the retry. PostgreSQL reports serialization failures as 40001 and deadlocks as 40P01. Missing codes appear as unknown. Look up the transaction ID and zero-based attempt in each observation's aborts list. Unlike coverage hits, these totals count individual failures, so one capture can contribute multiple times.

Each abort's `outstanding` field identifies a request without a completed operation at rollback, or a commit request. It is null if neither was outstanding. Line numbers start at one in the capture's trace.jsonl. For two outstanding writes on different keys, `opposing_request` links the peer when each transaction had already written the key requested by the other. Both `write_line` fields identify first completed writes before both requests. These are client observations. They cannot establish server lock ownership or exclude other deadlock participants.

For complete version 2 PostgreSQL archives, count captures that exhibit each behaviour. A checker repeat never adds a capture. The report rejects duplicate trace hashes and uses the delivery checks above. It pools observations by isolation and retains archive paths, versions and hashes for review. Supply comparable environments when interpreting differences.

```sh
python scripts/experiments/register_coverage.py result/si-captured result/sweep/experiment
```

The four read sources are initialization, the reading transaction, a different transaction in the same session and another session. Compare consecutive reads of a key within one transaction only when it has no intervening write to that key. Count keys written by multiple committed sessions once per capture. These counts use the committed history. Retry counts use completed attempts after the first, and final aborts count transactions whose last attempt aborted. Neither shared keys nor retries establish an isolation violation. Missing behaviours can be impossible under a given isolation or workload.

The examples list greedily selects captures covering the most remaining behaviours. To try a missing behaviour, select untried free-running plans observed at the other isolation. Keep all input archives in place. The first target observation in sorted path and case order supplies the image ID, connection reference, budget and checker settings. The generated experiment uses unknown expectations. Inspect the selection before running it against a disposable database with the connection variables above.

```sh
python scripts/experiments/register_coverage.py result/si-captured result/sweep/experiment --target TRANSACTION_READ_COMMITTED --prepare result/proposal
python scripts/experiments/run.py result/proposal/experiment.yaml --output result/probe
python scripts/experiments/register_coverage.py result/si-captured result/sweep/experiment --target TRANSACTION_READ_COMMITTED --evaluate result/probe
```

Evaluation recomputes the selection from the same baseline paths and checks the configuration, plan hashes and trace freshness. It reports observed gains, missed predictions and remaining gaps. Include the probe archive in the next baseline. The selector stops when no new eligible plan has evidence for a remaining gap. It does not synthesize operations or guarantee that a prior interleaving will recur.

### Select new plans for coverage gaps

When another isolation has no useful example, generate a batch offline and pass the same directory to preparation and evaluation. Run the capture command with the disposable PostgreSQL environment above. Keep the baseline, manifest and generated plans unchanged.

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/pool examples/plans/coverage.properties
python scripts/experiments/register_coverage.py result/si-captured --target TRANSACTION_READ_COMMITTED --candidates result/pool --prepare result/selection
python scripts/experiments/run.py result/selection/experiment.yaml --output result/selected-probe
python scripts/experiments/register_coverage.py result/si-captured --target TRANSACTION_READ_COMMITTED --candidates result/pool --evaluate result/selected-probe
```

The example generates 32 general register plans with seed 43. The selector checks file digests and generation metadata, skips plans already run freely at the target isolation and greedily covers remaining gaps. Ties follow manifest order. With `--candidates`, the pool replaces the cross-isolation candidate list. The ordinary Java loader still validates plans at execution.

Predictions assume commits. A read following a local write can see that write. Initial reads, same-session reads and stable rereads otherwise require no competing writer for that key. A write resets the reread sequence. Shared writes are candidates for multi-session write coverage. The selector makes no predictions for cross-session reads, changed rereads, retries or final aborts. Evaluation counts all actual gains, including unpredicted ones. Add the probe to the next baseline. When no plan covers another gap, preparation stops without creating an experiment.

### Synthesize register plans and compare schedules

Use an image built with the `directed/v1` loader. Generation needs only Python and the experiment dependencies. For collection, start the disposable PostgreSQL instance and export the four `ISOVISTA_PG_TEST_` variables described above. Run from the repository root and choose new output directories.

```sh
python scripts/experiments/directed.py lost_update --paired --image isovista:local --output result/lost-input
python scripts/experiments/run.py result/lost-input/experiment.yaml --output result/lost
python scripts/experiments/read_changes.py result/lost --directed-pair
```

Both cases use identical plan bytes. The serial control starts the second session's operations after the first session's last commit. The directed case makes both transactions read zero before either writes and orders the two commits. The comparison checks the plan hash, both schedules, isolation, database and driver versions, and every checker run. It reports changed read slots from serial to directed, with trace lines, writer versions and commit intervals.

For write skew, compare against serializability with PostgreSQL running at repeatable read.

```sh
python scripts/experiments/directed.py write_skew --target TRANSACTION_REPEATABLE_READ --checkers PolySER SMT_SER --paired --image isovista:local --output result/skew-input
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

Pass multiple goals before the flags to combine them. Independent patterns use separate keys. Shared operations may cover additional behaviours. A changed reread or lost update takes precedence over write skew for the expected verdict. The serial control always expects acceptance. `--paired` requires at least one of these three anomaly goals. A checker rejection under a stronger specification does not establish a PostgreSQL defect.

The generated experiment fixes input hashes and defaults to three runs each of PolySI, SMT_SI and Viper, 240 seconds per run, 2 GiB and one CPU. Archive verification regenerates the plan and gates from the recipe and checks committed operations, wait signals, read values and history projection. A rollback invalidates a scheduled run. Neither retry nor final abort is a synthesis goal.

#### Break a write-skew ring

Use `--sessions N` for any goal combination. The default is 2 and the generator accepts 2 through 64. Each session needs a JDBC connection. Choose a size within the database connection budget and the collector's wait timeout. The serial schedule chains whole sessions in ID order. For lost updates all N reads finish before the first overwrite. For changed rereads the other N−1 sessions commit in sequence between the two reads. In a write-skew ring each transaction reads the previous session's key before its owner writes it, wrapping from session 1 to session N.

```sh
python scripts/experiments/directed.py write_skew --sessions 3 --break-ring --target TRANSACTION_REPEATABLE_READ --checkers PolySER SMT_SER --image isovista:local --output result/ring-input
python scripts/experiments/run.py result/ring-input/experiment.yaml --output result/ring
python scripts/experiments/read_changes.py result/ring --directed-pair
```

`--break-ring` requires write skew alone. It creates N+2 captures including the full ring, serial control and one control per writer. In `cut-i`, the successor waits for writer i to commit before reading. All other gates stay in place. The report checks each cut against the full ring and requires exactly one changed read, from zero to the named writer's version. For two sessions a cut can yield the serial read values. The three-session example runs 30 checker jobs with the default repeat count.

To evaluate the other specification on the exact same histories, use any complete paired archive. The new YAML pins the image, budget, repeats and history hashes. It selects all register checkers for the other specification and computes expectations separately. Replay needs Docker but no database.

```sh
python scripts/experiments/cross_spec.py result/ring --prepare result/ring-si.yaml
python scripts/experiments/run.py result/ring-si.yaml --output result/ring-si
python scripts/experiments/cross_spec.py result/ring --verify result/ring-si
```

### Compile a dependency graph

Use [the diamond](../../examples/plans/graph-diamond.json) or [two intersecting cycles](../../examples/plans/graph-split.json) with the disposable PostgreSQL connection above. Each session has one transaction. A row `["RW", 1, 2]` means T1 reads zero before T2 replaces it. A row `["WR", 2, 1]` means T1 reads T2's committed version. Use 2–16 sessions numbered from 1, and 1–128 distinct rows without self edges. The compiler sorts rows by type and endpoints and assigns one register per row in that order. The extra constant register anchors snapshots, provides a wait slot before writes and pads transactions to equal lengths.

```sh
python scripts/experiments/dependency_graph.py examples/plans/graph-diamond.json --target TRANSACTION_REPEATABLE_READ --flips --image isovista:local --repeats 1 --output result/diamond-input
python scripts/experiments/run.py result/diamond-input/experiment.yaml --output result/diamond
python scripts/experiments/cross_spec.py result/diamond --prepare result/diamond-si.yaml
python scripts/experiments/run.py result/diamond-si.yaml --output result/diamond-si
python scripts/experiments/graph_report.py result/diamond --cross result/diamond-si --html result/diamond.html
```

The last command verifies both archives and prints JSON. Omit `--cross` to use only the original archive. Omit `--html` to avoid the Graphviz `dot` dependency. The standalone desktop page highlights all edges on cycles, shows a witness or feasible order and lists read and write line numbers in each case's trace. It labels unchecked specifications as predictions. The split example requires READ COMMITTED and can use `--checkers PolySI SMT_SI Viper`. The default checker set is PolySER and SMT_SER. Default repeats are three.

The planner orders read events and commit blocks at READ COMMITTED. For REPEATABLE READ, each snapshot S precedes its commit C. RW requires the reader's S before the writer's C, and WR requires the writer's C before the reader's S. The single-writer restriction removes write-order choices. A cycle in those constraints rules out SI. A cycle on transaction nodes rules out serializability. Infeasible target schedules stop before any database work. The optional `--flips` attempts one change per key with the same operations, skipping and listing infeasible schedules for that fixed operation order. Changing a single edge can leave other cycles intact.

The serial control uses subset dynamic programming. Choosing the first transaction of a subset costs one changed read per incoming edge from another member, plus the optimum for the remaining subset. This minimizes changed edge reads across all serial orders of these transactions. It does not minimize history size or changes to SQL statements. The verifier rebuilds the recipe from the frozen plan, validates waits and committed observations, and compares the actual read differences to that optimum.

#### Rebuild from a committed history

```sh
python scripts/experiments/graph_source.py result/diamond/inputs/directed.txt result/source
python scripts/experiments/dependency_graph.py result/source/graph.json --image isovista:local --output result/rebuilt-input
python scripts/experiments/run.py result/rebuilt-input/experiment.yaml --output result/rebuilt
python scripts/experiments/graph_source.py result/diamond/inputs/directed.txt result/source --verify result/rebuilt
```

The extractor requires zero initialization, one transaction per nonzero session and at most one business write per key. It rejects repeated identical dependency rows. It records the source digest, original transaction and session IDs and read, source and write line numbers. Read-only constants and local reads add no cross-transaction dependencies. Verification checks the normalized typed graph after fresh collection. Original key identities, operation order and history bytes can differ.

### Solve version and session orders

Use [the multi-writer skew example](../../examples/plans/version-skew.json) with the disposable PostgreSQL setup above. Start from the repository root with new output paths.

```sh
python scripts/experiments/version_experiment.py examples/plans/version-skew.json --target TRANSACTION_REPEATABLE_READ --orders 4 --repeats 1 --image isovista:local --output result/versions-input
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

The planner supports 1–64 keys and 1–128 external reads. Up to 4,096 combinations before filtering it enumerates per-key permutations. Larger inputs use [shared writer constraints](#variable-sessions-and-repeated-writes). Session order (SO) requires a commit before the next transaction starts. WW links successive writers. WR links a source to its reader. RW links a reader to the next overwrite by another transaction when the immediate successor is external. READ COMMITTED uses separate statement reads and a write/commit block. REPEATABLE READ uses one snapshot per transaction and requires the previous conflicting writer to commit before that snapshot. A cyclic timeline cannot be scheduled.

`--orders` selects up to 64 feasible orders in deterministic order, default 1. Each uses the same plan and read sources. The serial control keeps the first selected WW chains and SO, minimizing changed read slots by subset dynamic programming. Each candidate next transaction must have all required predecessors in the prefix. Its cost counts reads whose latest committed writer in that prefix differs from the target. The reported minimum is conditional on those WW chains. The default checker group is PolySER and SMT_SER with three repeats. Each case pins the plan, schedule and constraints file. The ordinary replay and recapture commands apply.

The desktop diagrams show the measured chains. The checker input contains session order and read values but omits the measured commit order. Predictions therefore search all version orders again without collection-only WW constraints. A rejection requires excluding every combination. The JSON includes the search method or enumeration count, a feasible order or a sample cycle, and separate fixed-order results. See [an alternative legal order](../../examples/plans/version-alternate.json) and [a lost update](../../examples/plans/version-lost.json). Both run at READ COMMITTED. Use `--html` with Graphviz installed, or omit it for JSON alone.

For a session-only comparison run [two sessions](../../examples/plans/version-session.json) and [four independent sessions](../../examples/plans/version-independent.json) at READ COMMITTED with identical checker and budget settings. Run `python scripts/experiments/version_report.py result/two result/four` on the two capture archives. This compares the directed cases and requires matching operations, values, transaction IDs, measured WW chains, database, driver, image and checker settings.

To re-synthesize from text, run `python scripts/experiments/graph_source.py result/versions/inputs/directed.txt result/extracted --versioned`. Feed `result/extracted/graph.json` to `version_experiment.py`, collect again, then repeat the extraction command with `--verify result/new-capture`. The extractor normalizes session, transaction and key IDs, preserves session and read order, and omits read-only constants. It leaves WW unconstrained because numeric write values do not establish commit order. Verification checks the original digest, normalized sessions, writer sets, read sources and local operations. Unsupported inputs include in-session interleaving, external reads after writes, stale local reads, external reads of intermediate writes and nonzero initialization.

#### Variable sessions and repeated writes

Use an image built with the `directed/v2` loader. Run the same sequence above, starting with either of these inputs and choosing a fresh archive path. The first example collects two RR orders plus a serial control. The second collects all six RC orders plus a serial control.

```sh
python scripts/experiments/version_experiment.py examples/plans/version-ragged.json --target TRANSACTION_REPEATABLE_READ --orders 2 --repeats 1 --image isovista:local --output result/ragged-input
python scripts/experiments/version_experiment.py examples/plans/version-shared.json --orders 6 --repeats 1 --image isovista:local --output result/shared-input
```

[The first example](../../examples/plans/version-ragged.json) uses three sessions of unequal lengths. An optional `tail` lists all writes and local reads, in transaction order within each transaction. A pair `[1, 2]` writes key 2 in T1 and `[1, -2]` reads its latest local value. Each declared writer must write the corresponding key at least once. At most 256 tail operations are allowed. The entire tail runs after the external reads. Two anchor reads provide the snapshot and gate positions. No placeholder transactions or padding operations are added in v2. An intermediate write may be read locally, but only the last write to a key in each transaction participates in external WR and WW dependencies. The desktop report distinguishes local reads and lists the intermediate values.

[The second example](../../examples/plans/version-shared.json) has three writers on each of sixteen keys. Their commit order must agree across all shared keys. The raw product is 6 to the power of 16. The search chooses the direction of a pair once for all its keys, applies transitive order constraints and prunes prefixes that already have a cycle. The capture search honors requested WW constraints. SI and SER predictions independently search without those constraints. A budget of 100,000 search nodes applies to each search. Exhaustion is an error and cannot establish rejection. Large capture searches stop after finding a 65th feasible order. In that case `feasible_orders` is null, `feasible_lower_bound` is 65 and `exhaustive` is false. The maximum number selected for a run remains 64.

### Run an adaptive coverage campaign

Use one complete version 2 archive that already contains the target isolation. The example below allows at most five additional PostgreSQL captures. Run the first command with the disposable instance and environment variables described above. It uses the baseline image ID, connection reference, checker list, limits and repeat count. Each round runs one plan, so five rounds with three checkers and three repeats can start up to 45 checker jobs. The round limit does not change transaction retry limits.

```sh
python scripts/experiments/coverage_campaign.py result/si-captured --target TRANSACTION_READ_COMMITTED --rounds 5 --probe-retry --output result/campaign
python scripts/experiments/coverage_campaign.py result/si-captured --target TRANSACTION_READ_COMMITTED --rounds 5 --probe-retry --verify result/campaign
```

With a baseline collected using a `directed/v1` capable image, add `--directed` to both commands to synthesize the remaining supported read and write goals in one capture before sampling. Use the same `--directed-sessions N` on collection and offline verification to change the directed width. Free-running probes keep their own session counts. Outside READ COMMITTED the controller leaves changed rereads open. Each directed round saves the plan and schedule in its synthesis directory and requires all requested behaviours to be observed. Retry exploration still requires `--probe-retry` and a free-running plan. Existing campaigns retain their previous behaviour without the flag.

Each decision uses the baseline and all verified observations so far at the target isolation. The first applicable rule wins.

| Missing behaviour | Next capture |
| --- | --- |
| Initial read, own write read, or isolation-specific reread | Use the checked repeat-read schedule. RC can expose a changed reread and a cross-session read. RR and SERIALIZABLE expect a stable reread. |
| Multiple writing sessions under RC | Run the serial-update control. |
| Same-session reads, stable rereads or multiple writing sessions | Generate 32 plans with two sessions, two transactions each, four operations per transaction and four keys. Select an untried plan with the largest predicted gain. |
| Retry with `--probe-retry` enabled | Generate 32 plans with two sessions, one transaction each, eight operations and two keys. Look for opposite first-write orders. A retry is counted only if recorded. |

Both generated workloads use uniform keys, a read ratio of 0.5 and the legacy Java register generator. The seed is `--seed` (default 43) plus the one-based round number minus one, including control rounds. Every batch is checked against the requested parameters and manifest. Ties follow manifest order. Free-running plans have unknown verdicts. The controller never tries to force a terminal abort. Coverage measures observed behaviours, not database correctness.

Read `coverage.json` for the initial and final counts, remaining gaps and stop reason. `round_limit` means the capture budget was used. `no_candidate` means this batch had no eligible plan. `no_supported_gap` means the enabled strategies have no further target. `complete` means all nine behaviours were observed. Each round retains selection.json, the experiment archive, observed.json and any generated pool. A missed prediction stays open. An unexpected gain counts.

The verification command recomputes decisions and results offline. Keep the same paths, baseline, controls, options and generated pools. It does not start Docker or connect to PostgreSQL. A failed round stops the campaign and preserves evidence. Do not rerun into the same directory. Use the [interrupted capture procedure](#recover-an-interrupted-capture) on the affected round's experiment directory where applicable.

## Locate changed reads

Compare repeated **database executions** in one version 2 archive. Use a sweep with at least two executions per plan. For comparisons across archives, the [reproduction report](run-history-reduction.md#compare-marked-cycles) includes the same `read_changes` entries.

```sh
python scripts/experiments/read_changes.py result/sweep/experiment
```

The command verifies the archive, groups by plan hash, isolation, driver, database version and schedule hash, and compares each later case with the lexicographically first case in its group. Singleton groups contribute no pairs. The output includes equal histories. A byte difference without a changed read can reflect writes or transaction outcomes.

Each entry identifies a session, transaction, operation and key. A null side means the read was absent from that committed history. Follow one-based line numbers in each case's `captures/<case>/trace.jsonl`. Only final committed attempts contribute. For each observed nonzero value, the report looks up the unique writer of that key and value on each side where it committed. The source flag marks the version actually read. Zero denotes initialization.

Compare the first operation, the read and the writer's commit request and acknowledgement **within one trace**. Times are client nanoseconds. An acknowledgement strictly before the read and a request strictly after it are distinguished from overlap or tied endpoints. Missing request times can leave the order unknown. These intervals do not identify a server commit instant or snapshot boundary. A changed read alone does not establish a violation.

## Compare updates with a shared predecessor

Build the current image and use the disposable PostgreSQL connection above. Both READ COMMITTED cases use the same frozen two-session plan. Only the schedule changes.

```sh
python scripts/experiments/run.py benchmarks/experiments/si-shared-update.yaml --output result/shared-update
python scripts/experiments/register_coverage.py result/shared-update
```

In `shared-read`, both transactions read zero before either writes. Transaction 1 writes one and commits before transaction 2 writes two. SI expects rejection. In `serial-update`, transaction 2 starts its read after the first commit and observes one. SI expects acceptance. Verification checks the schedule, operation order, commit acknowledgments, read values and frozen history. A retry invalidates the controlled observation. Neither case changes the retry budget.

The example is history 21 from the following batch. Compare the generated point-1-history-21.json byte for byte with examples/plans/shared-update.json.

```sh
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --save-plans result/shared-pool examples/plans/shared-update.properties
```

Set `workload.sampling=split` to use general/v2. The generator mixes a separate seed for each session and purpose before sampling reads and keys. This avoids the observed early-draw correlation in short general/v1 workloads. Omitting the property preserves general/v1 and its existing plan bytes. A v2 plan requires a v2-capable JAR and has a separate instance identity.

## Exercise conflicting register writes

With a disposable PostgreSQL server and the four connection variables above, run the two free-running plans three times each. This workload can produce deadlocks and retries. Each capture runs three SI checkers once.

```sh
python scripts/experiments/run.py benchmarks/experiments/si-write-conflicts.yaml --output result/write-conflicts
python scripts/experiments/register_coverage.py result/write-conflicts
python scripts/experiments/read_changes.py result/write-conflicts
```

To target a missing retry, pass the optional flag `--probe-retry` alongside `--candidates` during both preparation and evaluation. The selector considers pairs of transactions in different sessions that first write two shared keys in reverse order. The selection records the transaction IDs and keys in the first transaction's order. This is a contention opportunity only. A completed run without retries records a miss. Repeated writes do not change the order, and checker repeats do not rerun the database. The selector never predicts final aborts.

The general generator produced 64 plans with seed 43, two sessions, one transaction per session, eight operations, two uniform keys and read proportion 0.5. Plan 17 first writes keys in opposite orders. Plan 42 first writes them in the same order. They differ in other operations too. Both run at READ COMMITTED without scheduled waits. Outcomes depend on interleaving, so the experiment leaves expectations unknown.

For a retry, inspect the abort SQLSTATE, rollback and subsequent attempt in trace.jsonl. Only committed attempts enter history.txt. For a lost update candidate, inspect `shared_predecessors` in each coverage observation. Each group lists the source write and committed transactions from distinct sessions that read this version before their own first write to that key. Line numbers refer to history.txt, starting at one. Repeated reads of the same version use the last matching read before the first write. A transaction can appear in more than one group if it observed different versions. Compare the counts by checker in `verdicts`. These count runs on the same frozen history. The diagnostic leaves the nine coverage categories unchanged. SI forbids overlapping writers of that key. If they were serialized, the second could no longer read that same predecessor under the unique-version assumption. This is an SI check on an RC history.

The [fixed five-operation history](../../benchmarks/regression/si-lost-update/history.txt) isolates that constraint. The SMT_SI register adapter checks a more general condition after internal consistency and before calling the native solver. Suppose A and B both read versions from S. A writes a key B read from S, and B writes a key A read from S. Neither can have finished before the other started. If they also share a write key, SI forbids both commits. Without that shared key, write skew can be admissible. The check uses actual version sources and gives no special ordering to transaction ID zero.

A rejection here can have no native solve time. The raw library alone accepted this example with pruning both enabled and disabled. The adapter check does not cover all possible solver discrepancies.

## Enumerate small SI histories

The independent event model in [si_cases.py](../../scripts/experiments/si_cases.py) generates synthetic histories, with no database or solver dependency. Each writer has a separate session and one transaction. It reads before writing, touches a nonempty subset of two keys for writes, and reads an untouched third key from transaction zero to establish initialization. The two-writer family allows an empty read set on the two variable keys. The three-writer family requires a nonempty read set on those keys. Each value identifies its writer.

The model enumerates begin and commit events. A transaction takes its snapshot at begin. Writers with intersecting write sets cannot overlap in an all-committed execution. Enumeration retains one legal event order for each observable result. Missing results in this finite model are rejected. The schedule in oracle.json describes a possible execution of the synthetic history. It is not a JDBC wait file.

Run from the repository root. With no case selection the tool streams the entire family as JSON Lines. Use zero-based case numbers and a new directory to prepare an experiment. These examples select a serial chain and the three-writer conflict. The latter reduces to the [nine-operation fixture](../../benchmarks/regression/si-write-chain/history.txt) after removing the sentinel.

```sh
python scripts/experiments/si_cases.py --writers 3 --cases 5 200 --prepare result/si-pair --image isovista:matrix
python scripts/experiments/run.py result/si-pair/experiment.yaml --output result/si-pair-check
```

To exercise larger connected groups with the same expected verdicts, add `--append-writers 12` to the first command and choose a fresh output directory. The two cases then contain 16 transactions each, including initialization. Each extra transaction reads key 3 from transaction zero and writes a fresh version of key 1 in a new session. Every valid schedule can append these transactions serially. No original transaction reads their writes, so removing them from any legal execution preserves the original reads. The case number still refers to the original family. The extended ID ends in `-plus12`.

### How SMT_SI confirms a register acceptance

Register histories must supply a write for every read, including reads of initial values. Each key and value pair identifies one write. The adapter checks these assumptions before native verification. Transaction zero has no implicit priority in the event order.

After native acceptance, the Java adapter groups sessions transitively by shared keys. For at most eight transactions per group, including initialization when present, [SnapshotOrder](../../src/main/java/checker/VeriStrong_SI/SnapshotOrder.java) enumerates commit orders. The earliest possible snapshot includes the session predecessor, all external read sources and all earlier writers of keys the transaction writes. If an observed version has already been overwritten at that point, no later snapshot can restore it.

For larger groups, [SnapshotEvents](../../src/main/java/checker/VeriStrong_SI/SnapshotEvents.java) keeps all transactions, including read-only observers. It gives each transaction a begin event and a later commit event. Session predecessors and external read sources must commit before the reader begins. Writers of the same key cannot overlap. For an external read, every competing writer must commit before the source commits or after the reader begins. This allows a concurrent overwrite during the reader's execution. Local reads were already checked for internal consistency.

[EventOrder](../../src/main/java/checker/VeriStrong_SI/EventOrder.java) tries a topological order of the required edges. For a violated choice, it uses reachability to rule out alternatives that would close a cycle. It adds forced edges before branching on unresolved choices. A legal order satisfies every choice. An impossible group suffices to reject the history.

Compare the [accepted chain](../../benchmarks/regression/si-long-accept/history.txt) with the [rejected chain](../../benchmarks/regression/si-long-reject/history.txt). In the first, T8 and T9 can start after T7 and overlap. The extra write by T9 in the second forces T9 to finish before T8 starts, hiding the version of key 1 that T8 must read from T7.

For each key, an update that reads a version and then writes the key must be the next writer after its source. No other writer can overwrite the source before this snapshot or overlap the update. Two distinct updates claiming the same predecessor, an update claiming two different predecessors, or a cycle of such dependencies makes the history impossible. Repeated reads of the same version give just one link.

The adapter follows these links to partition the writers of each key into segments. A writer without links forms its own segment. No writer of that key can fit inside another segment. The last writer of one segment must commit before the first writer of the other begins, in either direction. This order applies only to writers of that key.

Group segments by the session of their first writer. Within each such chain, session order fixes the order of the heads. Requiring each tail to commit before the next head begins orders the whole chain, even when the tail runs in a different session. Segments from other chains can still fit in the gaps. Their relative order requires a choice for each cross-chain pair.

For a version with an immediate update successor, the reader must begin before that successor commits. For a segment tail with one external reader, that reader's begin event bounds subsequent writers; when multiple transactions read the same tail version on a key, the adapter introduces a single auxiliary reader-barrier event after all those readers' begin events. Within a session chain, the next head's commit bounds the preceding tail's reader barrier directly.

Rather than expanding quadratic cross-session writer pairs or read/segment pairs upfront, [EventOrder](../../src/main/java/checker/VeriStrong_SI/EventOrder.java) stores each key's segments compactly and verifies non-overlap and tail-read visibility per topological pass in O(m log m) time. Its topological scheduler defers opening transactions whose commits still wait on other events and schedules writer sinks (writers with no dependents) last so unrelated writes do not needlessly overlap or overwrite active snapshots. When a candidate order violates either disjointness or read visibility between two segments on the same key, both directions of the symmetric segment choice are tested against DAG reachability before branching.

The reachability-based search allows 2,048 transactions and 8,192 total events (transaction begins, commits, and auxiliary reader barriers) per group. Search shares 512 topological passes across branches and limits recursive depth to 64. These are work limits, independent of the outer checker timeout.

Groups exceeding either size limit but containing at most 16,384 transactions and 65,536 events get one topological pass without a reachability matrix. A cycle of mandatory edges proves infeasibility. Otherwise the adapter checks the proposed schedule against all clauses and every key's ordered segments. Adjacent segments must be disjoint, and all readers of the earlier tail must start before the next segment's first commit. Since disjoint segments have increasing commits, this also covers later segments. A valid schedule witnesses feasibility. A failed schedule leaves other orders open.

If this pass is inconclusive, the group exceeds the larger limits, or the bounded search runs out of work, the adapter logs an incomplete event check. It checks for a session returning to an earlier version of a key after observing or writing a different one. It then removes read-only observers and retries by connected group. If needed it removes write-only transactions whose versions no retained transaction reads, as in the [blind-write example](../../benchmarks/regression/si-write-chain-blind/history.txt), then unobserved writers that read only single-writer keys, and finally any remaining transactions whose writes are never externally read. Each reduction preserves session order, write disjointness and read sources of the retained projection. A rejection on a projection rules out the full history. If no contradiction is found, the original native acceptance stands and may still miss violations involving omitted or unchecked transactions. This confirmation applies only to SMT_SI register histories. Native rejections, SER and Elle are unchanged.

## Measure PolySI composition memory

The two inputs below exercise a key with two long update segments. They differ only in the final write. T207 reads the initial version of key 1, T208 reads T207's version, and T209 reads the version of key 2 written by T206. T208 and T209 can overlap until the extra write forces T209 to finish before T208 begins. T208 can then no longer read T207's version.

Build the image as at the start of this guide with the tag `isovista:poly-memory`. Run this Python snippet at the repository root with a fresh output directory.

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
image: isovista:poly-memory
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

Run `python scripts/experiments/run.py result/poly-memory/experiment.yaml --output result/poly-memory-check`. Check both verdicts, input fingerprints, image ID and measured limits before comparing peak container memory. Use distinct output directories and pinned images for different builds. The default here is one run per input for diagnosis. Increase repeats for a performance study.

PolySI forms paths by following one graph A edge and one graph B edge through a common transaction. [Composition](../../src/main/java/checker/PolySI/verifier/Composition.java) groups sources with exactly the same permitted destinations within each window of 16 targets. A private intermediate node represents each shared block. A cycle through that node contracts to a cycle on the original transactions, and every enabled pair still has a path. Single-source or single-target blocks use direct edges.

The logged A union C edge count measures physical solver edges, including edges to intermediate nodes. It does not count logical dependencies. Composition now runs in `SI_SOLVER_GEN_MONO_GRAPH` rather than `SI_SOLVER_GEN_GRAPH_A_UNION_C`. Compare the aggregate generation time across this change. Solver choices and the specific counterexample can differ across builds.
