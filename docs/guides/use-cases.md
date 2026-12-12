# Use Cases

Build and start IsoVista from this checkout. The upload demo runs locally and needs no database service. [Docker startup](../../README.md#run-this-checkout-with-docker)

## Demonstrate SI with uploaded histories

1. Open **Configuration** and choose **Presets → Default**. Open the **Workload Setting** card, turn on **Skip Generator**, and choose **Read-Write Register(Text)** as the history type. The default collector settings are sufficient because the run uses uploaded history.
2. Use **Upload** to select one file. Wait for the upload to finish, then select **Snapshot Isolation(PolySI)** in **Checker Setting** and click **Start**.
3. In **Runs**, find the new run and select **View**. The **Checker results** table shows the checker, isolation level, and verdict when a check completes. Return to **Configuration** and repeat the setup and upload for each file.

### Accept a valid history

Upload the known-good text history. PolySI reports `accept`, and the run produces no bug. [benchmarks/regression/si-valid-accept/history.txt](../../benchmarks/regression/si-valid-accept/history.txt)

### Explain a rejected history

Upload the recorded Dgraph history. PolySI reports `reject`. Open **Bugs** and select **View** on the counterexample from this run. [examples/histories/dgraph_si.txt](../../examples/histories/dgraph_si.txt)

- Start with the checker-marked cycle. Select a transaction to see its operations and use the legend to read the dependency labels on the edges.
- Select a cycle edge with derivation evidence and expand it to inspect the supporting transactions and dependencies. Collapse the derivation to return focus to the cycle, or switch to the full graph to see all archived context. PolySI can choose different witnesses across runs of the same history, so select an expandable edge in the graph you see.
- Select **Original DOT** to download `conflict.dot`, or select **Bug archive** to save it with `bug.json` and `bug_hist.txt`. The bug manifest attributes the counterexample to its checker and isolation level. The DOT records edge directions, labels, cycle markers, and derivation links.

For a worked example, compare the [cycle](../images/dgraph_si_bug_collapsed.png) with the [expanded derivation](../images/dgraph_si_bug_expanded.png). Follow the edge from transaction 429 to 400 on key 378. Expanding it reveals transaction 234 and the dependencies behind the edge.

### Inspect a failed run

Create a text file in a temporary directory containing the single line `invalid history line`. To create it and print its path on Windows, run the following in PowerShell.

```powershell
$demoHistory = Join-Path ([System.IO.Path]::GetTempPath()) ("isovista-invalid-{0}.txt" -f [guid]::NewGuid())
Set-Content -LiteralPath $demoHistory -Value 'invalid history line' -Encoding ascii
$demoHistory
```

On macOS or Linux, use the following commands.

```bash
demo_history="$(mktemp -d)/invalid-history.txt"
printf '%s\n' 'invalid history line' > "$demo_history"
printf '%s\n' "$demo_history"
```

Upload this file as read-write text and start the run. The text loader fails before PolySI checks the history. **Runs** shows **Failed** with no checker verdict. Download the failed run to inspect its `metadata.json`, input snapshot, and `output.log`. For the Java parser message from a Docker launch, use `docker logs isovista-demo`.

### Verify the run archive

Select **Download** in **Runs**. For the accept and reject scenarios, `run.json` records the run ID, checker results, and `history_source_sha256`. Compute SHA-256 on the uploaded file and on `history_source.txt` from the ZIP. Both values should match the source hash in `run.json`. The rejected run also includes the matching `bug_*/` directory with the original DOT.

## Compare SI checkers on the same history

1. Upload a single text history for all three checkers.
2. Select the PolySI, Viper, and VeriStrong snapshot isolation options in **Checker Setting**.
3. After the run, compare verdicts, total time, stage profiles, and runtime information.

![Runtime information](../images/runtime_info.png)

For a rigorous comparison, also record the history hash, timeout, memory limit, software versions, and machine environment. Compare semantic verdicts independently of the witness each checker emits, and record timeouts and execution errors separately. [Performance metrics](../plans/checking-and-analysis.md#metrics)

## Execute a generated workload against a local database

1. Start a disposable MySQL or PostgreSQL test database. [Standalone Compose files and test credentials](../../scripts/standalone/README.md)
2. Enter its JDBC URL, credentials, collector type, and database isolation level.
3. Turn off **Skip Generator**, configure a small workload and one compatible checker, then start the run.
4. Inspect logs and artifacts before increasing the workload size.

Record the database isolation level and checker specification separately. When IsoVista runs in Docker, use a JDBC host reachable from its container. On Docker Desktop, `host.docker.internal` addresses services published on the host. Grant the test account permission to create and drop private tables in `dbtest`.
