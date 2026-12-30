# Offline PolySI history reduction

Use [reduce.py](../../scripts/experiments/reduce.py) to shorten a rejected text register history for inspection. PolySI must reject both the input and result under snapshot isolation with a marked directed cycle. By default the witness can change.

## Run the Dgraph example

Run from the repository root. Build `isovista:local` or substitute another local IsoVista image with the same PolySI CLI. The Docker engine needs the CPU, memory and swap controls used by the SI experiment runner. [Local build](../../README.md#run-this-checkout-with-docker)

```bash
python -m pip install -r scripts/experiments/requirements.txt
python scripts/experiments/reduce.py examples/histories/dgraph_si.txt --image isovista:local --output result/reduction/dgraph --max-attempts 40
```

Use a new output directory for each run. Supply committed operations with unique write values per key and a leading write-only transaction with ID 0. Each recorded read must have a committed source write in the original history. Original transaction and session IDs are retained.

Two independent baseline runs and a fresh final check fall outside `--max-attempts`. The search removes chunks of transactions with dependent readers, then chunks of operations, preserving sources, required initialization and retained line bytes. Each check has its own container, 30 seconds, one CPU quota, 2 GiB and zero swap. Only rejections with matching evidence advance the search. Inconclusive checks stop it and leave diagnostics.

## Preserve a marked cycle

For the [paired lost-update example](run-si-experiment.md#synthesize-register-plans-and-compare-schedules), use the same image and pass the reference DOT from that history.

```sh
python scripts/experiments/reduce.py result/lost/inputs/directed.txt --image isovista:matrix --preserve-cycle result/lost/runs/directed-PolySI-001/run_check/bug_0/conflict.dot --output result/lost-reduced
```

The [parser](../../scripts/experiments/witnesses.py) requires one closed marked cycle. Both baselines, every retained candidate and the independent final check must match directed transaction IDs, dependency types, keys and label multiplicities. Line and label order may vary. Inspect `reference.dot`, the required edges and digest in `checker.json`, and `matched` in `attempts.json`.

This option preserves the marked dependencies. Unmarked context, operation positions and transaction contents may change. The check does not establish root-cause equivalence or global minimality.

## Verify the output

| Artifact | Evidence |
| --- | --- |
| `original_history.txt` | Exact input snapshot |
| `checker.json` | Image ID, checker, isolation, resource budget and required witness class |
| `attempts.json` | Ordered proposals, history hashes, verdicts and witness matches |
| `runs/` | Candidate inputs, cgroup records, logs and Java run archives |
| `reduced_history.txt` and `counterexample.dot` | Input and original DOT from an independent final Docker check |
| `reduction.json` | Before and after sizes, hashes, attempt counts, elapsed time and final check ID |

The candidate order depends on earlier checker responses. Elapsed time and the chosen witness can vary. Compare the final sizes, hashes and witness directly.

The [mutual read-from regression](../../benchmarks/reduction/si-mutual-wr.txt) is a synthetic three-transaction cycle. With a budget of 12 attempts the search found no smaller matching candidate, and the final archive retained its six original operations.

## Compare marked cycles

Run these offline commands from the repository root. Supply PolySI register DOT files only. The first command groups candidates and retains the original paths and SHA-256 hashes. The second takes a baseline followed by one or more [fresh recaptures](run-si-experiment.md#verify-replay-and-recapture). Both print JSON.

```sh
python scripts/experiments/witnesses.py result/first/counterexample.dot result/second/counterexample.dot
python scripts/experiments/reproduction.py result/si-captured result/recaptured-1 result/recaptured-2
```

Each [candidate](../../scripts/experiments/witnesses.py) describes one cycle of at most 512 marked edges. Grouping ignores transaction IDs, key names, rotation and label order. It preserves direction, session-order edges, repeated keys and label multiplicity. Review unmarked context, operations and values separately. Unsupported DOT stays ungrouped.

[reproduction.py](../../scripts/experiments/reproduction.py) counts each complete recapture once, excluding the baseline and checker repeats. Compare `rejects` and `same_candidate` against `captures`. A null count means the baseline has no unambiguous candidate. Missing or inconsistent explanations count as unresolved rejects. A referenced but missing DOT or inconsistent bug metadata fails validation. Keep the report's DOT digest because the source archive does not pin the graph bytes.

Use the same PostgreSQL and driver versions. The delivery checks still apply, including known expectations. Incomplete or unexpected runs stop the report. Keep failed attempts separately and report them alongside any rate calculated from complete captures. Reused trace bytes fail validation. Distinct traces alone cannot prove independent execution. Keep database provisioning records and review the original graphs before drawing conclusions.
