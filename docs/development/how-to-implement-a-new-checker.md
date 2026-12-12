# Add a checker

Start with the [Checker interface](../../src/main/java/checker/Checker.java) and a working adapter. [PolySI](../../src/main/java/checker/PolySI/PolySI.java) produces DOT graphs, [Elle](../../src/main/java/checker/elle/Elle.java) supports optional SVG output, and [Viper](../../src/main/java/checker/Viper/Viper.java) runs an external tool without a graph.

## Register the implementation

1. Implement `Checker<KeyType, ValType>` under `src/main/java/checker/`. Expose a unique public static `NAME` and a public `Properties` constructor for reflection.
2. Map one unambiguous `checker.isolation` value to that name and the intended `IsolationLevel` in [ConfigParser](../../src/main/java/util/ConfigParser.java). Check the [current mappings](../../ROADMAP.md#21-配置键) for conflicts.
3. To expose the checker in the UI, add the option in [Configuration.vue](../../frontend/src/features/configuration/Configuration.vue) and verify the value received by the Java parser.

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
