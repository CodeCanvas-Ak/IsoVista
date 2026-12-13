# Check a RUBiS auction across one StoreBid

An item shows three bids, a highest price of 2000 cents and bidder 12 in the lead. Another bidder offers the same price. The price and leader stay the same while the bid count becomes four. Can the summary and the public bid history observed by a reader belong to one snapshot?

The writer follows [Narula et al., OSDI 2014, Figure 6](https://www.usenix.org/system/files/conference/osdi14/osdi14-paper-narula.pdf#page=9). It records a public bid, increments the count, and changes the highest price and leader only for a strictly higher bid. [ViewBidHistory and StoreBid](https://www.cs.ubc.ca/~wohlstad/cascon2011.pdf#page=10) motivate the item-to-bids query. IsoVista supplies the two-statement read schedules, deterministic IDs, integer cents and checks. These choices cover a subset of RUBiS. The leader is provisional. There is no auction close, proxy bidding, bid admission policy, multi-unit pricing or competing writer.

## Reproduce the two databases

Run from the repository root with Docker and project submodules available. Use fresh output directories.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:rubis .
docker pull postgres:16-alpine
python scripts/experiments/rubis_bid.py --output result/auction-pg
python scripts/experiments/rubis_bid.py --h2 --output result/auction-h2
python scripts/experiments/rubis_bid.py --recheck result/auction-pg --output result/auction-recheck
python scripts/experiments/rubis_bid.py --report-only result/auction-h2 --output result/auction-report
```

Each product runs six plans at READ COMMITTED (RC) and REPEATABLE READ (RR). The [experiment](../../scripts/experiments/rubis_bid.py) verifies the plan, trace, hashes, isolation, initial and final tables, ordered results, writer effects and differences. The database is closed before the SI checks. Either complete archive supports checker replay with `--recheck` or Python-only reconstruction with `--report-only`. Open `report.md` for links to each `auction_diff.json`. Each row in `results.json` includes the product version and history digest.

## What the reader sees

- **Split** reads one item summary, waits for the writer to commit, then lists the bids for that item. Compare `first_item` with `from_second_bids`, the summary recomputed from the actual second query.
- **Joined** uses the same LEFT JOIN twice with the commit between them. Each statement returns the summary and all matching bids. A row with no matching bid represents an empty list. Compare each summary with its own rows, then compare the two results. A change between statements can violate SI even when each result is internally consistent.

| Plan | Read strategy | Effect of the committed bid | RC, both | H2 2.2.222 RR | PostgreSQL 16.16 RR |
| --- | --- | --- | --- | --- | --- |
| [split](../../benchmarks/rubis-bid/split.json) | Split | 2500 cents, bidder 14 leads | reject | reject | accept |
| [tie](../../benchmarks/rubis-bid/tie.json) | Split | 2000 cents, bidder 12 stays in front | reject | reject | accept |
| [raise](../../benchmarks/rubis-bid/raise.json) | Joined | Same bid as split | reject | accept | accept |
| [lower](../../benchmarks/rubis-bid/lower.json) | Joined | 1700 cents, count increases | reject | accept | accept |
| [first](../../benchmarks/rubis-bid/first.json) | Joined | First bid for item 3 | reject | accept | accept |
| [outside](../../benchmarks/rubis-bid/outside.json) | Split | Item 2 changes, reader watches item 1 | accept | accept | accept |

These are snapshot isolation (SI) verdicts on the observations. An SI rejection alone does not establish that the database violated its configured isolation level. H2 RR first accesses the Bids table after commit in the split schedule. Joined reads access both tables before commit. See [H2 statement dependencies](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/engine/SessionLocal.java#L1532-L1570), [PostgreSQL RR snapshots](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-REPEATABLE-READ) and the [SmallBank comparison](smallbank-balance.md).

## Inspect the CLI and evidence

Use JDK 11 and Maven with native dependencies available for PolySI.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/rubis-bid/tie.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/rubis-bid/tie.json benchmarks/rubis-bid/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/rubis-bid/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only rubis-
```

The [plan](../../src/main/java/generator/rubis/AuctionPlan.java) uses `rubis-bid/v1` and `input.mode` of `split` or `joined`. Both `readItem` and `bid.item` select IDs 1–3. Bid IDs are positive increasing integers, with 1–4 preloaded. New IDs must exceed 4. Bidder IDs and integer cents must be positive. Item 3 starts empty with zero count, price and leader. The latest bid appears first, and the earliest ID wins an equal-price tie.

The [collector](../../src/main/java/collector/AuctionCollector.java) uses private Items and Bids tables on H2 or POSTGRES-SAVE. It reads back the writer’s insert and update and checks all committed rows through a separate connection. Inspect `capture.json` for SQL, actual isolation, `final_items` and `final_bids`. Tracing is required. Add `--collect-only` to omit checks. Set `history.path` in a copy of the [offline configuration](../../benchmarks/rubis-bid/offline.properties) to import another capture.

[AuctionSnapshot](../../src/main/java/checker/AuctionSnapshot.java) verifies the observed summary and complete ordered bids against the preload. Even identical aggregates can hide a wrong bidder or a missing row. Missing evidence, a changed predicate, unconfirmed commits or invalid StoreBid effects skip both checks. [PolySI](../../src/main/java/checker/PolySI/AuctionProjection.java) uses only recognizable pre- and post-commit versions of each component. Key 2i represents item i’s summary, key 2i+1 its ordered bid list. Version 0 precedes the insert and version 1 includes it. An unrelated auction has distinct keys. The logical registers in `auction_versions.txt` encode only this bounded experiment. The projection does not evaluate SQL.

Fixed histories include [mixed versions across two statements](../../benchmarks/regression/rubis-split/history.json), [stable reads](../../benchmarks/regression/rubis-stable/history.json), [a tie](../../benchmarks/regression/rubis-tie/history.json), [an empty auction](../../benchmarks/regression/rubis-first/history.json) and [a deliberately inconsistent join](../../benchmarks/regression/rubis-mixed/history.json). The last case is synthetic.
