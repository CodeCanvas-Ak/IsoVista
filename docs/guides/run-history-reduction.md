# Offline PolySI history reduction

Use the reducer to shorten a rejected read-write register history for graph inspection and regression. The current checker contract is PolySI under snapshot isolation. Both the original and the shortened history must produce `reject` with a directed cycle of checker-marked edges. By default, the transactions and dependencies chosen for the final witness can differ from those in the original DOT.

## Run the Dgraph example

Run from the repository root. Build `isovista:local` or substitute another local IsoVista image with the same PolySI CLI. The Docker engine needs the CPU, memory and swap controls used by the SI experiment runner. [Local build](../../README.md#run-this-checkout-with-docker)

```bash
python -m pip install -r scripts/experiments/requirements.txt
python scripts/experiments/reduce.py examples/histories/dgraph_si.txt --image isovista:local --output result/reduction/dgraph --max-attempts 40
```

Use a new output directory for each run. The first version accepts committed text operations, unique write values per key, and a leading write-only transaction with ID 0. Each recorded read must have a committed source write in the original history. Original transaction and session IDs are retained.

The reducer starts with two independent baseline checks. It tries contiguous chunks of whole transactions first and removes dependent readers with a deleted writer. It then tries removing chunks of operations, keeping the original source of each remaining read and the initialization of each retained key originally initialized in transaction 0. It retains the original line order and bytes. The limit counts proposed candidates, with the baseline and final checks outside that total. Each checker run uses a separate Docker container, a 30-second wall deadline, one CPU quota, 2 GiB memory and zero swap. A candidate accepted by PolySI or rejected without a marked cycle stays out of the reduction. An inconclusive checker run stops the search and leaves its diagnostics in the archive.

## Preserve a marked cycle

A combined [directed experiment](run-si-experiment.md#synthesize-register-plans-and-compare-schedules) may expose more than one violation. To focus on a particular PolySI witness, pass its DOT from the same input history. For example, after running the paired lost-update example, use the following command.

```sh
python scripts/experiments/reduce.py result/lost/inputs/directed.txt --image isovista:local --preserve-cycle result/lost/runs/directed-PolySI-001/run_check/bug_0/conflict.dot --output result/lost-reduced
```

The reference must contain one supported closed marked cycle. Both baseline checks, every retained candidate and the fresh final check must match its directed edges by source and destination transaction ID, dependency types, key IDs and label multiplicity. Line order and label order may vary. The reducer saves reference.dot and records its SHA-256 and required edges in checker.json. A rejection with a different cycle has `matched=false` in attempts.json. A mismatch on either baseline or the final check prevents publication of a reduced history.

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

With the same input, budget and conclusive checker responses, candidate order and the attempt log are deterministic. Runtime measurements and the raw witness chosen by the checker can vary. The search returns the smallest history it encountered within its configured deletion schedule. This is offline history reduction. Database replay and global minimality are outside the current contract.

The [mutual read-from regression](../../benchmarks/reduction/si-mutual-wr.txt) is a synthetic three-transaction cycle. With a budget of 12 attempts the search found no smaller matching candidate, and the final archive retained its six original operations.

## Compare marked cycles

Run these offline commands from the repository root. Supply PolySI register DOT files only. The first command groups candidates and retains the original paths and SHA-256 hashes. The second takes a baseline followed by one or more [fresh recaptures](run-si-experiment.md#verify-replay-and-recapture). Both print JSON.

```sh
python scripts/experiments/witnesses.py result/first/counterexample.dot result/second/counterexample.dot
python scripts/experiments/reproduction.py result/si-captured result/recaptured-1 result/recaptured-2
```

A candidate describes one directed cycle of up to 512 marked edges. Edge positions start at zero. Each list in `keys` describes one key through its edge positions and dependency types. The comparison ignores transaction IDs, key names, rotation and label order. It retains direction, session order, repeated keys and label multiplicity. Unmarked context, operations and values require manual review. Unsupported shapes stay separate. This parser expects the current exporter format and does not validate arbitrary DOT or establish the origin of a supplied graph.

Each case contributes one observation per complete recapture. The baseline and checker repeats are excluded from the denominator. Compare `rejects` and `same_candidate` separately against `captures`. A null match count means the baseline lacks an unambiguous candidate. Missing explanations, unsupported graphs and disagreements across repeated explanations count as unresolved rejects. A referenced but missing DOT fails the comparison. The associated bug.json must agree with the checker, isolation, verdict, graph reference and parsed history fingerprint. The SHA-256 of bug_hist.txt must match that fingerprint. The report records the current DOT hash. The original archive does not bind the graph bytes to a hash, so retain the report for later comparison.

Use the same PostgreSQL and driver versions. The delivery checks still apply, including known expectations. Incomplete or unexpected runs stop the report. Keep failed attempts separately and report them alongside any rate calculated from complete captures. Reused trace bytes fail validation. Distinct traces alone cannot prove independent execution. Keep database provisioning records and review the original graphs before drawing conclusions.
