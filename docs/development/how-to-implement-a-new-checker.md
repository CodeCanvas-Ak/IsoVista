# Add a checker

Start with [PolySER](../../src/main/java/checker/PolySI/PolySER.java) for a minimal [Checker](../../src/main/java/checker/Checker.java) adapter. Identify its input model, initial state, read sources, write uniqueness and handling of aborted operations before choosing a comparison group.

## Register the implementation

Add the adapter under `src/main/java/checker/` and its selection in the [shared catalog](../../src/main/resources/isovista-checkers.json). [CheckerCatalogTest](../../src/test/java/checker/CheckerCatalogTest.java) exercises discovery, legacy mappings and supported formats. Keep native loading out of metadata discovery.

[GET /checkers](../../backend/run_inputs.py) filters the catalog to text and Elle. [Vue](../../frontend/src/features/configuration/Configuration.vue) loads the result dynamically. The [fallback menu test](../../frontend/src/features/configuration/options.test.js) checks the offline options against the same catalog. Enable `registerComparison` only when the adapter meets the [text-register protocol](../../scripts/experiments/protocol.py).

## Support a predicate history

Follow the binding in [PredicateType](../../src/main/java/workload/PredicateType.java). Opt into the format and implement its verification and applicable limitation hooks. [CheckerRunner.runPredicate](../../src/main/java/checker/result/CheckerRunner.java) handles incomplete observations. Document what a projection loses, especially filtered rows, changes between queries and aborted attempts.

## Reuse the verification path

- For PolySI or PolySER, extend the shared [verifier](../../src/main/java/checker/PolySI/verifier/PolyVerifier.java) and [solver](../../src/main/java/checker/PolySI/verifier/PolySolver.java) where both specifications agree.
- For JNI, check [worker selection and configuration](../../src/main/java/checker/result/IsolatedCheckerRunner.java). Exercise a positive timeout with the packaged JAR, including process cleanup and evidence transfer.
- For external tools, follow [Viper](../../src/main/java/checker/Viper/Viper.java) or [Elle](../../src/main/java/checker/elle/Elle.java). Register child PIDs, preserve diagnostics and verify exit status and fresh output. A failed tool must never produce a semantic rejection.

## Define the input and result

Use the [result path](../../src/main/java/checker/result/CheckerRunner.java) for status, millisecond timings and counterexamples. Reuse a stage name only when its measurement boundaries match. For DOT, preserve edge direction, parallel edges, dependencies and cycle markers through the [graph API](../../ROADMAP.md#14-fastapi-与-vue-契约). Keep the rejected history even when no graph is available.

## Verify the change

Choose [fixed histories](../../benchmarks/regression/) with independently justified expectations. The [manifest test](../../src/test/java/regression/RegressionManifestContractTest.java) checks both verdicts per catalog implementation. Exercise incompatible input and tool failures separately. Use the [build and strict regression commands](../../ROADMAP.md#22-环境与常用命令) for native and external tools.

```sh
mvn -B -Dtest=CheckerCatalogTest,CheckerRunnerTest,RegressionManifestContractTest test
```
