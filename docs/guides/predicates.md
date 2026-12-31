# SQL predicates across a concurrent commit

In each experiment A reads before and after B commits. Under snapshot isolation (SI), one initial snapshot must explain both reads. Each plan fixes a narrow workload, query and schedule. The results apply to these observations. They do not measure benchmark throughput or establish a database defect at a weaker isolation level.

| Experiment | What to compare | Regression prefix |
| --- | --- | --- |
| [Range insert](#range-insert) | Complete rows inside a closed interval | `range-` |
| [Stock-Level](#stock-level) | Item identities behind an unchanged count | `stock-` |
| [SmallBank Balance](#smallbank-balance) | Amounts and versions across a transfer | `balance-` |
| [RUBiS bid](#rubis-bid) | Auction summary and complete bid list | `rubis-` |
| [Twitter timeline](#twitter-timeline) | Bound author IDs and visible posts | `timeline-` |

For multiple writers see [YCSB Scan](ycsb-scan.md) and [doctor duty](doctor-duty.md).

## Run and audit

From the repository root with [submodules initialized](../../README.md#run-this-checkout-with-docker), build one image. Run any subset of the following examples. Each output directory must be new.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:predicates .
docker pull postgres:16-alpine
python scripts/experiments/range_insert.py --image isovista:predicates --output result/range
python scripts/experiments/stock_level.py --image isovista:predicates --output result/stock
python scripts/experiments/smallbank_balance.py --image isovista:predicates --output result/bank-pg
python scripts/experiments/rubis_bid.py --image isovista:predicates --output result/auction-pg
python scripts/experiments/twitter_timeline.py --image isovista:predicates --output result/feed-pg
```

The [shared runner](../../scripts/experiments/predicate.py) uses a disposable PostgreSQL instance with no published ports. It checks table cleanup and stops the database before checking the captured histories. The last three scripts also support `--h2` for in-memory H2. All five support `--recheck` to run the checkers again without JDBC and `--report-only` to audit a complete archive with Python alone.

```sh
python scripts/experiments/smallbank_balance.py --image isovista:predicates --h2 --output result/bank-h2
python scripts/experiments/smallbank_balance.py --image isovista:predicates --recheck result/bank-h2 --output result/bank-recheck
python scripts/experiments/smallbank_balance.py --report-only result/bank-h2 --output result/bank-report
```

- Start with `report.md` and `results.json` for case names, versions, hashes and verdicts. The tables below give baselines at READ COMMITTED (RC) and REPEATABLE READ (RR).
- Under `captures/<case>/run/captures/capture-1/`, [ScheduledCollector](../../src/main/java/collector/ScheduledCollector.java) records SQL and actual isolation in `capture.json`, ordered steps in `trace.jsonl` and the observed rows and commits in `history.json`. Discard incomplete captures from comparisons.
- Under `checks/<case>/run/`, compare `run.json` with the difference files below. Missing observations or unconfirmed writes can cause a skip. A complete but unexpected row set may trigger rejection by the direct checker while the projection skips. Only `accept` and `reject` are verdicts.
- [PredicateType](../../src/main/java/workload/PredicateType.java) maps formats to loaders, collectors and checker methods. Range uses Viper for the second check. The other four use bounded PolySI projections with initial version 0 and writer version 1. The shared runner sets a positive timeout, so eligible PolySI checks run in a [worker JVM](../../src/main/java/checker/result/IsolatedCheckerRunner.java). A projection checks register dependencies inferred from the observations.

### Run one plan

Use JDK 25 and the relevant native tools. For each row above, substitute the linked plan and its sibling `h2.properties` or `offline.properties`, then use the matching regression prefix.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/stock-level/swap.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/stock-level/swap.json benchmarks/stock-level/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/stock-level/offline.properties
java --enable-native-access=ALL-UNNAMED -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only stock-
```

Use `--load-plan` to check a file and print its digest and planned counts: `sessions` and `pending_transactions` are the planned JDBC sessions and logical actor transactions, `operations` is `unknown` (predicates emit SQL statements and domain events rather than a fixed `Operation` list), and `attempts`/`retries` are the exact schedule counts where deterministic and `unknown` where they depend on database runtime retries (for example doctor duty). Use the executed capture for observed counts. Pass a trusted `--sha256 HASH` to load or execute. Predicate plans include their own schedule and require tracing. Add `--collect-only` to defer checks. To recheck another history, point `history.path` in a copy of the offline configuration to its `history.json`.

## Range insert

The [range script](../../scripts/experiments/range_insert.py) checks `range-insert/v1` over initial keys 5, 10, 30 and 35. Both scans return every `(id, val)` in `id BETWEEN 10 AND 30`, ordered by ID. The insert must affect exactly one new row.

| PostgreSQL isolation | Insert ID | First scan IDs | Second scan IDs | Expected SI |
| --- | --- | --- | --- | --- |
| READ COMMITTED | 20 | 10, 30 | 10, 20, 30 | reject |
| REPEATABLE READ | 20 | 10, 30 | 10, 30 | accept |
| READ COMMITTED | 40 | 10, 30 | 10, 30 | accept |
| REPEATABLE READ | 40 | 10, 30 | 10, 30 | accept |

[RangeSnapshot](../../src/main/java/checker/RangeSnapshot.java) compares both scans with the preload in `range_diff.json`. A complete empty result is valid for an empty range. To run without Viper, set `checker.isolation=RANGE_SNAPSHOT_ISOLATION` in the [H2 configuration](../../benchmarks/range/h2.properties).

The [Viper adapter](../../src/main/java/history/serializer/ViperHistorySerializer.java) saves `viper_range/` with J0 for initialization, J1 for the two scans and J2 for the confirmed fresh write. At revision `d7b694b`, a direct insert with a zero absence marker missed the [phantom](../../benchmarks/regression/range-phantom/history.json). Viper also accepted an [omitted initial row](../../benchmarks/regression/range-omitted/history.json). The adapter therefore requires an exact first scan and a second matching either the initial range or that range with the eligible insert. Neither checker emits DOT here.

## Stock-Level

[TPC-C §2.8](https://www.tpc.org/tpc_documents_current_versions/pdf/tpc-c_v5.11.0.pdf#page=44) counts distinct items from the last 20 district orders whose home stock is below a threshold. The benchmark permits weaker consistency. This [experiment](../../scripts/experiments/stock_level.py) repeats an instrumented query over three reduced tables.

[The generator](../../src/main/java/generator/tpcc/TpccGenerator.java) fixes the preload. The default [plan](../../src/main/java/generator/tpcc/StockLevelPlan.java) uses warehouse 1, district 2 and threshold 15. Each read covers 100 lines from orders 3001–3020 and seven stock rows, including home stock for remotely supplied item 11. The swap moves items 11 and 12 from 14 and 15 units to 15 and 14. The outside control changes 31 and 32.

| Plan | Isolation | First low items | Second low items | Expected SI |
| --- | --- | --- | --- | --- |
| [swap](../../benchmarks/stock-level/swap.json) | READ COMMITTED | 11, 21 | 12, 21 | reject |
| swap | REPEATABLE READ | 11, 21 | 11, 21 | accept |
| [outside](../../benchmarks/stock-level/outside.json) | READ COMMITTED | 11, 21 | 11, 21 | accept |
| outside | REPEATABLE READ | 11, 21 | 11, 21 | accept |

[StockSnapshot](../../src/main/java/checker/StockSnapshot.java) checks the window, lines, quantities, versions and aggregate in `stock_level_diff.json`. [StockProjection](../../src/main/java/checker/PolySI/StockProjection.java) accepts only fixed membership, exact first reads, known quantity/version pairs and consistent aggregates. In `stock_versions.txt`, each key is `(warehouse << 32) | item`. A count of two hides the substitution.

## SmallBank Balance

[SmallBank Figure 2 and Example 11](https://www.vldb.org/pvldb/vol14/p2141-vandevoort.pdf#page=4) motivate Balance by name and Amalgamate. This [experiment](../../scripts/experiments/smallbank_balance.py) uses non-locking reads. The separate [point workload](transaction-plans.md#smallbank-transactions) locks rows.

- **Split** reads savings by name, then checking after the transfer. Alice’s 1000 cents of old savings and zero new checking yield 1000, although her committed totals are 1200 and zero.
- **Pair** joins the three tables twice. Alice and Bob’s combined 3600 cents can hide the move from (1200, 2400) to (0, 3600). The [collector](../../src/main/java/collector/BalanceCollector.java) verifies all eight rows and a total of 12000 cents.

| Plan | What A reads | Writer | RC on both | H2 2.2.222 RR | PostgreSQL 16.16 RR |
| --- | --- | --- | --- | --- | --- |
| [split](../../benchmarks/smallbank-balance/split.json) | Alice’s savings, then her checking | Alice to Bob | 1000, reject | 1000, reject | 1200, accept |
| [pair](../../benchmarks/smallbank-balance/pair.json) | Alice and Bob, twice | Alice to Bob | changed, reject | stable, accept | stable, accept |
| [reverse](../../benchmarks/smallbank-balance/reverse.json) | Alice and Bob, twice | Bob to Alice | changed, reject | stable, accept | stable, accept |
| [outside](../../benchmarks/smallbank-balance/outside.json) | Alice and Bob, twice | Carol to Dave | stable, accept | stable, accept | stable, accept |

This split-versus-join difference recurs below. In H2 2.2.222, a split read first touches the second table after commit. See [statement dependencies](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/engine/SessionLocal.java#L1532-L1570) and [first snapshot per map](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/mvstore/tx/TransactionMap.java#L487-L503). [PostgreSQL RR](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-REPEATABLE-READ) uses a transaction snapshot across the reads.

[BalanceSnapshot](../../src/main/java/checker/BalanceSnapshot.java) compares rows and subtotals in `balance_diff.json`. In [`balance_versions.txt`](../../src/main/java/checker/PolySI/BalanceProjection.java), keys 2i−1 and 2i denote savings and checking for customer i. The split case has an RW edge on savings and a WR edge on checking. [Input validation](../../src/main/java/history/BalanceHistory.java) excludes a split read of the recipient, whose unchanged savings cannot establish the first edge.

## RUBiS bid

[StoreBid](https://www.usenix.org/system/files/conference/osdi14/osdi14-paper-narula.pdf#page=9) and [ViewBidHistory](https://www.cs.ubc.ca/~wohlstad/cascon2011.pdf#page=10) motivate this [experiment](../../scripts/experiments/rubis_bid.py). A bid increments the count. Only a strictly higher price changes the leader. The [input](../../src/main/java/history/AuctionHistory.java) selects an item from 1–3 and a bid ID above 4. Bids appear newest first. This model excludes closing, proxy bidding and competing writers.

- **Split** compares `first_item` with `from_second_bids`, the summary reconstructed from the later query.
- **Joined** repeats a LEFT JOIN returning the summary and bids. Empty results preserve the item. Check each statement’s consistency and then compare the two.

| Plan | Read strategy | Effect of the committed bid | RC, both | H2 2.2.222 RR | PostgreSQL 16.16 RR |
| --- | --- | --- | --- | --- | --- |
| [split](../../benchmarks/rubis-bid/split.json) | Split | 2500 cents, bidder 14 leads | reject | reject | accept |
| [tie](../../benchmarks/rubis-bid/tie.json) | Split | 2000 cents, bidder 12 stays in front | reject | reject | accept |
| [raise](../../benchmarks/rubis-bid/raise.json) | Joined | Same bid as split | reject | accept | accept |
| [lower](../../benchmarks/rubis-bid/lower.json) | Joined | 1700 cents, count increases | reject | accept | accept |
| [first](../../benchmarks/rubis-bid/first.json) | Joined | First bid for item 3 | reject | accept | accept |
| [outside](../../benchmarks/rubis-bid/outside.json) | Split | Item 2 changes, reader watches item 1 | accept | accept | accept |

[AuctionSnapshot](../../src/main/java/checker/AuctionSnapshot.java) checks summaries and ordered rows in `auction_diff.json`. [AuctionProjection](../../src/main/java/checker/PolySI/AuctionProjection.java) maps the summary to key 2i and its bid list to 2i+1 in `auction_versions.txt`. The [synthetic mixed join](../../benchmarks/regression/rubis-mixed/history.json) tests inconsistent components.

## Twitter timeline

BenchBase’s [GetTweetsFromFollowing](https://github.com/cmu-db/benchbase/blob/main/src/main/java/com/oltpbenchmark/benchmarks/twitter/procedures/GetTweetsFromFollowing.java#L26-L62) passes the followed IDs to a second query. Its [InsertTweet](https://github.com/cmu-db/benchbase/blob/main/src/main/java/com/oltpbenchmark/benchmarks/twitter/procedures/InsertTweet.java#L26-L36) targets a separate table. This [experiment](../../scripts/experiments/twitter_timeline.py) writes directly to `tweets` and can change membership in the same transaction.

- **Split** binds the original list (2, 3, 5) to the second query. A new follow cannot expand that parameter list.
- **Joined** repeats a LEFT JOIN. Losing author 5 changes membership even though this author has no posts.

| Plan | Reader | Writer | RC, both | H2 2.2.222 RR | PostgreSQL 16.16 RR |
| --- | --- | --- | --- | --- | --- |
| [mixed](../../benchmarks/twitter-timeline/mixed.json) | Split | Unfollow 3 and post as 3 | reject | reject | accept |
| [joined](../../benchmarks/twitter-timeline/joined.json) | Joined | Same as mixed | reject | accept | accept |
| [follow](../../benchmarks/twitter-timeline/follow.json) | Joined | Follow 4, whose post 104 already exists | reject | accept | accept |
| [silent](../../benchmarks/twitter-timeline/silent.json) | Joined | Unfollow 5 | reject | accept | accept |
| [post](../../benchmarks/twitter-timeline/post.json) | Joined | Post as 2 | reject | accept | accept |
| [outside](../../benchmarks/twitter-timeline/outside.json) | Joined | Post as 4 | accept | accept | accept |
| [frozen](../../benchmarks/twitter-timeline/frozen.json) | Split | Follow 4 and post as 4 | accept | accept | accept |
| [split-post](../../benchmarks/twitter-timeline/split-post.json) | Split | Post as 2 | reject* | reject* | accept |

The table shows [TimelineSnapshot](../../src/main/java/checker/TimelineSnapshot.java) verdicts. In `mixed`, unfollowing author 3 and adding post 105 together produces a decisive difference. Under H2 RR and both products’ RC, `timeline_diff.json` records `before=[103,102,101]`, `after=[103,101]`, `observed=[105,103,102,101]` and `visible_in_neither=[105]`.

[TimelineProjection](../../src/main/java/checker/PolySI/TimelineProjection.java) assigns key 1 to membership and keys 2–5 to authors’ post lists in `timeline_versions.txt`. In `mixed` the RW edge on key 1 opposes the WR edge on key 3. **An asterisk marks a PolySI skip.** In `split-post`, a post-only writer leaves membership unchanged. Only the observed schedule establishes that A’s first read preceded B’s commit.
