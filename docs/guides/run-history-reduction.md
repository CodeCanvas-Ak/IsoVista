# Offline PolySI history reduction

Use the reducer to shorten a rejected read-write register history for graph inspection and regression. The current checker contract is PolySI under snapshot isolation. Both the original and the shortened history must produce `reject` with a directed cycle of checker-marked edges. The transactions and dependencies chosen for the final witness can differ from those in the original DOT.

## Run the Dgraph example

Run from the repository root. Build `isovista:local` or substitute another local IsoVista image with the same PolySI CLI. The Docker engine needs the CPU, memory and swap controls used by the SI experiment runner. [Local build](../../README.md#run-this-checkout-with-docker)

```bash
python -m pip install -r scripts/experiments/requirements.txt
python scripts/experiments/reduce.py examples/histories/dgraph_si.txt --image isovista:local --output result/reduction/dgraph --max-attempts 40
```

Use a new output directory for each run. The first version accepts committed text operations, unique write values per key, and a leading write-only transaction with ID 0. Each recorded read must have a committed source write in the original history. Original transaction and session IDs are retained.

The reducer starts with two independent baseline checks. It tries contiguous chunks of whole transactions first and removes dependent readers with a deleted writer. It then tries removing chunks of operations, keeping the original source of each remaining read and the initialization of each retained key originally initialized in transaction 0. It retains the original line order and bytes. The limit counts proposed candidates, with the baseline and final checks outside that total. Each checker run uses a separate Docker container, a 30-second wall deadline, one CPU quota, 2 GiB memory and zero swap. A candidate accepted by PolySI or rejected without a marked cycle stays out of the reduction. An inconclusive checker run stops the search and leaves its diagnostics in the archive.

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
