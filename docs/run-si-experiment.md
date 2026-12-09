# Reproduce the SI checker comparison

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

## Resume and regenerate

```bash
python scripts/experiments/run.py benchmarks/experiments/si-comparison.yaml --output result/si-comparison --resume
python scripts/experiments/analyze.py result/si-comparison
```

Resume checks the plan, input hashes, image and execution environment. It skips finalized measurements and retains abandoned directories before retrying an interrupted check. A finalized timeout, OOM or error remains evidence. The command returns a nonzero status if any scheduled check lacks a verified expected verdict. Analysis still generates the report, including incomplete and divergent rows.

The archive holds `experiment.yaml`, `manifest.json`, the snapshotted inputs and separate run directories. Each scheduled measurement has a console log, a cgroup record and a normalized `measurement.json`. Completed Java runs attach the original CLI archive. The `analysis/` directory has Markdown, per-run and aggregate CSVs, plus SVG wall-time, memory and phase charts. The analysis reads only the archive and can run with Docker stopped. It excludes missing and nonconclusive measurements from performance aggregates, displays them in the verdict table, and records missing peaks and overlapping phases. Generated archives belong under ignored `result/`.
