# Add a checker

Start with the [Checker interface](../../src/main/java/checker/Checker.java) and a working adapter. [PolySI](../../src/main/java/checker/PolySI/PolySI.java) produces DOT graphs, [Elle](../../src/main/java/checker/elle/Elle.java) supports optional SVG output, and [Viper](../../src/main/java/checker/Viper/Viper.java) runs an external tool without a graph.

## Register the implementation

1. Implement `Checker<KeyType, ValType>` under `src/main/java/checker/`. Expose a unique public static `NAME` and a public `Properties` constructor for reflection.
2. Add a row to the [catalog](../../src/main/resources/isovista-checkers.json). Set `config` to the external selection, `checker` to the implementation's `NAME`, `isolation` to the resolved Java enum, and `label` to the profiler label. List the accepted history formats and possible counterexample formats. The CLI and regression runner use [CheckerCatalog](../../src/main/java/checker/CheckerCatalog.java) to reject duplicate names or a missing implementation. Delay native library loading until verification so metadata and other adapters remain usable.
3. To expose the checker in the UI, add the option in [Configuration.vue](../../frontend/src/features/configuration/Configuration.vue) and verify the value received by the Java parser.

Use [PolySER](../../src/main/java/checker/PolySI/PolySER.java) as a compilable adapter template. It connects the existing [SERVerifier](../../src/main/java/checker/PolySI/verifier/SERVerifier.java) to the CLI. The adapter accepts text register histories and the bounded doctor-duty projection, with distinct write values per key. It delegates internal consistency and solver checks to the verifier. `POLYSI_SERIALIZABLE` selects PolySER while `SERIALIZABLE` continues to select SMT_SER. Both resolve to the same specification. Profile labels are for display only.

Only enable `registerComparison` for a single unambiguous text-register selection per implementation under snapshot isolation or serializability. The [experiment protocol](../../scripts/experiments/protocol.py) requires unique write values, one counterexample format and a common specification for all selected implementations. The catalog describes possible outputs. The adapter still reports the actual format at runtime, including Elle's optional SVG.

```sh
mvn -B -Dtest=CheckerCatalogTest,ConfigParserTest,CheckerRunnerTest test
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --list-checkers
```

### Range inputs

`range` is a distinct typed history. A checker must explicitly opt in through `supportsHistoryType`, `rangeLimitation` and `verifyRange`. The default refuses this format. [RangeSnapshot](../../src/main/java/checker/RangeSnapshot.java) shows the bounded reference rule. [Viper](../../src/main/java/checker/Viper/Viper.java) has an additional input guard and keeps its native files in the run archive. The runner checks the observation contract before entering either adapter. Mark a range-only entry with `registerComparison: false`. Register fixed histories with `model: sql-range-insert` as in the [phantom case](../../benchmarks/regression/range-phantom/case.yaml). See the [experiment](../guides/range-insert.md) for the assumptions behind the verdicts.

### RUBiS bid inputs

Use `model: rubis-bid` and `history.type=rubis-bid` with `supportsHistoryType`, `auctionLimitation` and `verifyAuction`. Distinguish an empty list from missing evidence and track summary and list versions separately. See [StoreBid](../guides/rubis-bid.md).

### Twitter timeline inputs

Use `model: twitter-timeline` and `history.type=twitter-timeline` with `supportsHistoryType`, `timelineLimitation` and `verifyTimeline`. A split query binds the first following list. Only the joined control reads membership twice. Preserve authors without posts and declare any dependence on observed statement order. See [Twitter timeline](../guides/twitter-timeline.md).

### Doctor duty inputs

Use `model: doctor-duty` and `history.type=doctor-duty` with `supportsHistoryType` and `verifyDuty`. Validate the schedule, update effects, individual counts, outcomes and final rows before projecting. [Doctor duty](../guides/doctor-duty.md) compares PolySI and PolySER on committed transactions only. An empty final roster is a separate business observation.

### SmallBank Balance inputs

Use `model: smallbank-balance` and `history.type=smallbank-balance` with `supportsHistoryType`, `balanceLimitation` and `verifyBalance`. Distinguish the two components of one Balance from repeated joins. Keep cents and row versions separate. See [Balance and Amalgamate](../guides/smallbank-balance.md).

### YCSB Scan inputs

Use `model: ycsb-scan` and `history.type=ycsb-scan`. Implement `supportsHistoryType`, `scanLimitation` and `verifyScan`. Preserve returned order and distinguish changes within the prefix from inserts beyond the limit. See [YCSB Scan](../guides/ycsb-scan.md) for the guard on conversion to window versions.

### Stock-Level inputs

The [Stock-Level experiment](../guides/stock-level.md) uses `stock-level`. Use `CheckerRunner.runPredicate` with a typed history and opt in via `supportsHistoryType`, `stockLimitation` and `verifyStockLevel`. [StockSnapshot](../../src/main/java/checker/StockSnapshot.java) evaluates complete rows. [StockProjection](../../src/main/java/checker/PolySI/StockProjection.java) checks the additional assumptions needed to project versions into registers. Use `model: tpcc-stock-level` for fixed cases.

### PolySER integration size

Counting physical lines added for this adapter gives 84 lines across the adapter (54), catalog entry (1), Vue selection and compatibility guard (5), regression declarations (9) and SER comparison configuration (15). The existing SERVerifier (244 lines) and SERSolver (193 lines) are unchanged. These counts separate adapter wiring from shared catalog and runner infrastructure, tests and documentation. The [two-checker example](../guides/run-si-experiment.md#compare-serializability-checkers) checks the same register fixtures with both implementations.

## Define the input and result

| Hook | Contract |
| --- | --- |
| `supportsHistoryType` | Override the default when only particular formats are supported. The runner marks incompatible types as skipped |
| `verify` | Return `true` for acceptance and `false` for a verified violation. Propagate invalid input or tool failure explicitly |
| `getProfileInfo` | Report measured stages in milliseconds. Omit unavailable stages. Use existing names such as `Construction`, `Encoding`, `Pruning`, `Solving` or `Traversal` when the boundaries match |
| `outputDotFile` | For DOT output, write the last counterexample to the supplied path |
| `counterexampleFormat` and `outputCounterexample` | Override for SVG or no graph. Declare `none` for unsupported output and use the project's `NotImplementedException` for unavailable hooks |

Document initialization, write uniqueness, read sources, aborted operations and model assumptions. For external processes register the PID with `RuntimeInfoRecorder.addPid(process.pid())`, retain stdout and stderr and verify that the current invocation produced a valid verdict. [CheckerRunner](../../src/main/java/checker/result/CheckerRunner.java) separates timeouts, OOM, errors and skipped inputs from semantic results.

For DOT, preserve node and edge identity, direction, labels, `ops`, `relate_to`, `style` and `in_cycle` where applicable. Check the [graph API](../../ROADMAP.md#14-fastapi-与-vue-契约) and confirm the UI can display the archived evidence. A rejected history remains available even when there is no graph.

## Verify the change

Add a minimal accepted history and a rejected one with known expectations. Choose additional cases for assumptions the adapter relies on. For external tools, cover failure to start, invalid output, timeouts and exit-code handling. Verify the actual counterexample format and any reported stage units.

Run the [focused tests and relevant integration checks](../../ROADMAP.md#22-环境与常用命令). Add reproducible inputs to [the regression suite](../../benchmarks/regression/) with the intended checker, specification and verdict. Record any native libraries or external tools that remain unverified.
