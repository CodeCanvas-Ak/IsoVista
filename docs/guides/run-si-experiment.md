# Reproduce SI and serializability comparisons

Run from the repository root with Python 3.10 or newer and a local Linux Docker engine. The Docker engine must expose CPU quota, memory and swap cgroup controls. Use an isolated machine or run during a quiet period when collecting thesis measurements.

```bash
python -m pip install -r scripts/experiments/requirements.txt
docker build --build-arg "ISOVISTA_COMMIT=$(git rev-parse HEAD)" -t isovista:matrix .
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison
```

The example runs PolySI, SMT_SI and Viper on the same two text histories. It schedules three repeats per checker and history. The defaults allocate one CPU quota, 2 GiB cgroup memory with zero swap, and a 240-second deadline per container. This is a serial comparison of imported RW-register histories. Case IDs identify the fixtures, and measured transaction counts describe their sizes.

The runner snapshots each input and pins the Docker image by ID. It creates a fresh container and JVM for each check and records the limits read from the container's cgroup. If a run exceeds its wall budget, Docker stops the whole container. Docker OOM signals and cgroup OOM kills are recorded separately. The wall metric includes process startup, loading, verification and archiving. The kernel cgroup memory peak covers Java, checker subprocesses and cgroup-charged caches. On forced shutdown the terminal peak may be unavailable. Checker durations and individually reported phase timings are retained separately.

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

Version 1 accepts a group of compatible SI or SER implementations. The runner refuses mixed specifications before Docker starts. Version 2 capture and sweep configurations currently support SI only. Resume requires the original runner and protocol. For experiments made before the catalog change use the original checkout for resume, or regenerate reports offline with the current analyzer.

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

All sweep verdicts are observations. Each scatter point is the median for one capture, checker and verdict, positioned by the actual number of committed business transactions. `by-size.csv` gives the count, median and range of capture medians for each size, checker and verdict. It pools all other dimensions. The stage chart averages eligible runs within a capture and then gives each capture equal weight at the same size, checker and verdict. The timeline uses recorded Java start and end times. The completion chart uses every scheduled check, including missing and unconfirmed cases. Use `measurements.csv` for requested sizes, seeds, capture IDs, timings and individual outcomes.

## Resume and regenerate

```bash
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison --resume
python scripts/experiments/analyze.py result/si-comparison
python scripts/experiments/run.py benchmarks/experiments/si-captured.yaml --output result/si-captured --resume
python scripts/experiments/analyze.py result/si-captured
```

Resume checks the configuration, runner, original plan files, input hashes, image and execution environment. After the manifest has been written, capture runs resume without the database or credentials. An interrupted capture before the manifest requires a new output directory. Older archives can be analyzed offline. Resume skips finalized measurements and retains abandoned directories before retrying an interrupted check. A finalized timeout, OOM or error remains evidence. The runner returns a nonzero status for incomplete measurements, known-case mismatches, conflicting parsed fingerprints or differing verdicts on identical input bytes. Analysis still generates the report, including incomplete and divergent rows.

The archive holds `experiment.yaml`, `manifest.json`, the snapshotted inputs and separate run directories. Each scheduled measurement has a console log, a cgroup record and a normalized `measurement.json`. Completed Java runs attach the original CLI archive. The `analysis/` directory has Markdown, per-run and aggregate CSVs, plus SVG wall-time, memory and phase charts. The analysis reads only the archive and can run with Docker stopped. It excludes missing and nonconclusive measurements from performance aggregates, displays them in the verdict table, and records missing peaks and overlapping phases. Generated archives belong under ignored `result/`.
