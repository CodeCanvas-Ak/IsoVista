# SmallBank Balance across a concurrent Amalgamate

A customer has 1000 cents in Savings and 200 in Checking. A single transaction transfers all 1200 cents to a second customer. Can a reader report 1000 cents even though the only committed balances for the first customer are 1200 and 0?

[SmallBank transaction templates, Figure 2 and Example 11](https://www.vldb.org/pvldb/vol14/p2141-vandevoort.pdf#page=4) describe Balance by customer name, the three account updates in Amalgamate, and a split execution. IsoVista supplies the names, amounts, fixed interleaving, versions and two-customer control queries. The [existing point workload](workload-defaults.md#smallbank-transactions) remains available separately.

## Reproduce both products

Use Docker, the project submodules and new output directories from the repository root. The local image needs the current JAR.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:balance .
docker pull postgres:16-alpine
python scripts/experiments/smallbank_balance.py --output result/bank-pg
python scripts/experiments/smallbank_balance.py --h2 --output result/bank-h2
python scripts/experiments/smallbank_balance.py --recheck result/bank-h2 --output result/bank-recheck
python scripts/experiments/smallbank_balance.py --report-only result/bank-pg --output result/bank-report
```

Each product runs four plans at READ COMMITTED (RC) and REPEATABLE READ (RR). PostgreSQL gets a temporary isolated database. H2 runs in memory. Both modes finish collection and close the database before checking. Use either full archive with `--recheck` to run the checkers again or `--report-only` to rebuild with Python alone. The [audit script](../../scripts/experiments/smallbank_balance.py) checks the default plans, trace, hashes, JDBC isolation, balances and versions, committed ledger, differences and verdicts. Expected outcomes are specific to the tested products and schedules. Use `report.md` to inspect the differences and `results.json` for history hashes.

## Compare the observations

| Plan | What A reads | Writer | RC on both | H2 2.2.222 RR | PostgreSQL 16.16 RR |
| --- | --- | --- | --- | --- | --- |
| [split](../../benchmarks/smallbank-balance/split.json) | Alice’s savings, then her checking | Alice to Bob | 1000, reject | 1000, reject | 1200, accept |
| [pair](../../benchmarks/smallbank-balance/pair.json) | Alice and Bob, twice | Alice to Bob | changed, reject | stable, accept | stable, accept |
| [reverse](../../benchmarks/smallbank-balance/reverse.json) | Alice and Bob, twice | Bob to Alice | changed, reject | stable, accept | stable, accept |
| [outside](../../benchmarks/smallbank-balance/outside.json) | Alice and Bob, twice | Carol to Dave | stable, accept | stable, accept | stable, accept |

Each verdict tests snapshot isolation (SI) against the observed rows. A rejection does not establish a violation of the requested database isolation level.

In the split schedule A first joins Account to Savings by customer name. B reads both of Alice’s balances and Bob’s checking, clears Alice’s two rows, credits Bob’s checking and commits. A then joins Account to Checking and commits. The mixed result combines savings version 0 with checking version 1. See the [mixed fixture](../../benchmarks/regression/balance-split/history.json) and [stable fixture](../../benchmarks/regression/balance-stable/history.json).

The first split statement has no dependency on Checking. H2 RR [collects dependencies for each statement](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/engine/SessionLocal.java#L1532-L1570) and [retains the first snapshot for each map](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/mvstore/tx/TransactionMap.java#L487-L503). Checking is first accessed after B commits. [PostgreSQL RR](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-REPEATABLE-READ) uses the snapshot from the first data statement across both reads. The measured difference applies to these versions and this schema.

In the pair schedule each statement joins all three tables. Both customers together have 3600 cents throughout. The [pair fixture](../../benchmarks/regression/balance-pair/history.json) changes their balances from 1200 and 2400 to 0 and 3600. The combined total hides the change. A reads without row locks. B commits between the two statements in every plan.

## Inspect a single plan

Use JDK 11, Maven and the native dependencies for PolySI.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/smallbank-balance/split.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/smallbank-balance/split.json benchmarks/smallbank-balance/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/smallbank-balance/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only balance-
```

- The [explicit plan](../../src/main/java/generator/smallbank/BalancePlan.java) uses `smallbank-balance/v1`. Accounts 1–4 are alice, bob, carol and dave. Customer i starts with 1000i cents in Savings and 200i in Checking. Source and target must differ. In `pair`, A selects the named customer and the next ID, so the first ID must be 1–3. In `split`, the customer can be the source or an uninvolved customer. A split on the recipient alone would first read unchanged savings, which cannot establish the required dependency on the writer in the version graph.
- The [collector](../../src/main/java/collector/BalanceCollector.java) requires H2 or POSTGRES-SAVE and tracing. Use `--collect-only` for capture without checking. The initial ledger, A’s two observations, B’s three old rows and read-back writes, and both commit confirmations appear in `history.json`. The setup connection checks all eight balances and versions after both commits. Inspect `capture.json` for SQL, actual isolation and final rows. Total funds must remain 12000 cents.
- Import `history.type=smallbank-balance` via the [offline configuration](../../benchmarks/smallbank-balance/offline.properties). [BalanceSnapshot](../../src/main/java/checker/BalanceSnapshot.java) compares A’s rows, versions and subtotals to the frozen initial state, with distinct predicates for the split reads. The report includes `balance_diff.json`. Missing evidence, incomplete commits or a writer inconsistent with Amalgamate cause both checks to skip.
- [PolySI](../../src/main/java/checker/PolySI/BalanceProjection.java) projects only known row versions and verified account identities with consistent subtotals. It skips observations outside that domain. In `balance_versions.txt`, keys 2i−1 and 2i mean Savings and Checking. Values are write versions 0 and 1. Transactions 0, 1 and 2 represent preload, A and B. The split conflict graph has an RW edge on Alice’s savings and a WR edge on her checking. Names are immutable and excluded from the graph.
- This CLI experiment covers one writer, fixed account membership and a subset of SmallBank. It does not model concurrent customer changes, arbitrary transfers or the full workload mix.
