# Use Cases

[Start this checkout with Docker](../../README.md#run-this-checkout-with-docker). Importing a history requires no database.

## Demonstrate SI with uploaded histories

1. In **Configuration → Presets → Default**, open **Workload Setting**, enable **Skip Generator** and choose **Read-Write Register(Text)**.
2. Use **Upload file → Upload** and wait for completion. For a built-in sample, use **Built-in fixture** and select it from **Fixture**.
3. In **Checker Setting**, select **Snapshot Isolation(PolySI)** and click **Start**. Open **Runs → View** for **Checker results**. Expand **Checker assumptions** when available.

### Accept a valid history

Use the [known-good history](../../benchmarks/regression/si-valid-accept/history.txt). Expect `accept` and no bug.

### Explain a rejected history

Use the [recorded Dgraph history](../../examples/histories/dgraph_si.txt). Expect `reject`. Click **Inspect counterexample** in that checker’s row.

- Select a transaction or dependency in the graph or the inspection menu. **Expand derivation** appears when a cycle edge has supporting evidence. Use **Collapse derivation** or **View full graph** to change scope.
- **Original DOT** downloads `conflict.dot`. **Bug archive** includes the checker and isolation in `bug.json` and the rejected input in `bug_hist.txt`.

The selected cycle can vary. In this recorded example, compare the [cycle](../images/dgraph_si_bug_collapsed.png) with the [expanded derivation](../images/dgraph_si_bug_expanded.png). Follow the edge from transaction 429 to 400 on key 378. Expanding it reveals transaction 234 and the dependencies behind the edge.

### Inspect a failed run

Save `invalid history line` as the only line in a temporary plain-text file. Upload the file as read-write text and start the run. The text loader fails before PolySI checks the history. **Runs** shows **Failed** with no checker verdict. Download the failed run and inspect `metadata.json`, the input snapshot and `output.log`.

### Verify the run archive

Select **Download** in **Runs**. For the accept and reject scenarios, `run.json` records the run ID, checker results, and `history_source_sha256`. Compute SHA-256 on the uploaded file and on `history_source.txt` from the ZIP. Both values should match the source hash in `run.json`. The rejected run also includes the matching `bug_*/` directory with the original DOT.

## Compare SI checkers on the same history

Select **Snapshot Isolation** for PolySI, Viper and VeriStrong on one text input. Compare the verdicts before inspecting **Runtime Info** and **Statistics**. This [archived chart](../images/runtime_info.png) illustrates a session-count sweep. A single imported history provides no scaling curve.

For performance comparisons use the [same-budget runner](run-si-experiment.md). Keep timeouts and execution errors separate from verdicts.

## Execute a generated workload against a local database

1. Start a disposable MySQL or PostgreSQL test database. [Standalone Compose files and test credentials](../../scripts/standalone/README.md)
2. Enter its JDBC URL, credentials, collector type, and database isolation level.
3. Turn off **Skip Generator**, configure a small workload and one compatible checker, then start the run.
4. Inspect logs and artifacts before increasing the workload size.

Record the database isolation level and checker specification separately. When IsoVista runs in Docker, use a JDBC host reachable from its container. On Docker Desktop, `host.docker.internal` addresses services published on the host. Grant the test account permission to create and drop private tables in `dbtest`.
