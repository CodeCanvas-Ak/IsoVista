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

## Support a predicate history

The default `supportsHistoryType` excludes predicates. Opt in explicitly and implement the corresponding [Checker](../../src/main/java/checker/Checker.java) hooks. [PredicateType](../../src/main/java/workload/PredicateType.java) binds the loader, plan, collector, assumption and callbacks. [CheckerRunner.runPredicate](../../src/main/java/checker/result/CheckerRunner.java) checks completeness and adapter limitations before verification. Predicate-only entries use `registerComparison: false`.

| History and guide | Hooks | Required observations |
| --- | --- | --- |
| [range](../guides/range-insert.md) | `rangeLimitation`, `verifyRange` | Two complete closed-interval reads and the inserted key. Regression model `sql-range-insert` |
| [stock-level](../guides/stock-level.md) | `stockLimitation`, `verifyStockLevel` | Deduplicated items, rows and versions. Regression model `tpcc-stock-level` |
| [ycsb-scan](../guides/ycsb-scan.md) | `scanLimitation`, `verifyScan` | Ordered prefix, limit and displaced row |
| [smallbank-balance](../guides/smallbank-balance.md) | `balanceLimitation`, `verifyBalance` | Separate monetary amounts and versions for split reads and repeated joins |
| [rubis-bid](../guides/rubis-bid.md) | `auctionLimitation`, `verifyAuction` | Separate summary and bid-list versions, including empty lists |
| [twitter-timeline](../guides/twitter-timeline.md) | `timelineLimitation`, `verifyTimeline` | Bound author list for split queries, including authors without posts |
| [doctor-duty](../guides/doctor-duty.md) | `verifyDuty` | Attempts, roster, counts and outcomes. Only confirmed commits enter the projection |

## Reuse the verification path

[PolyVerifier](../../src/main/java/checker/PolySI/verifier/PolyVerifier.java) shares consistency checks, constraint generation, pruning, timings and witness fallback. [PolySolver](../../src/main/java/checker/PolySI/verifier/PolySolver.java) handles MonoSAT literals and conflict extraction. SI uses a composition graph and SER uses a merged dependency graph. Check both with the [comparison examples](../guides/run-si-experiment.md#compare-serializability-checkers).

A new JNI adapter also needs [worker eligibility and configuration](../../src/main/java/checker/result/IsolatedCheckerRunner.java). Exercise the packaged JAR with a positive timeout, verify the history and evidence returned by the worker, and check process cleanup. The fixed regression runner already isolates each check.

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
