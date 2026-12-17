# Check a timeline across a change in who the viewer follows

Viewer 1 follows authors 2, 3 and 5. The reader gets that list. A writer then removes author 3 from the list and adds post 105 by author 3 in one transaction. The reader fetches posts using the original list. Can it see post 105? Before the commit the post did not exist. After the commit its author is outside the viewer’s timeline.

## What comes from the benchmark

BenchBase’s [GetTweetsFromFollowing](https://github.com/cmu-db/benchbase/blob/main/src/main/java/com/oltpbenchmark/benchmarks/twitter/procedures/GetTweetsFromFollowing.java#L26-L62) reads followed authors and uses those IDs in a second query over tweets. The [author limit](https://github.com/cmu-db/benchbase/blob/main/src/main/java/com/oltpbenchmark/benchmarks/twitter/TwitterConstants.java#L43) is 20. Its [InsertTweet](https://github.com/cmu-db/benchbase/blob/main/src/main/java/com/oltpbenchmark/benchmarks/twitter/procedures/InsertTweet.java#L26-L36) writes to a separate `added_tweets` table.

IsoVista adapts the read pattern for a controlled snapshot isolation (SI) check. Posts go into the queried `tweets` table. A single writer can also change a relationship in the same commit. These choices make the change visible to the query. We use a fixed small graph, an exact list of parameters, all matching posts in descending ID order and a repeated join for comparison. This experiment covers a subset of the benchmark and makes no claim about the Twitter service.

## Reproduce the comparison

From the repository root, use Docker with project submodules available and fresh output directories.

```sh
python -m pip install -r scripts/experiments/requirements.txt
docker build -t isovista:timeline .
docker pull postgres:16-alpine
python scripts/experiments/twitter_timeline.py --output result/feed-pg
python scripts/experiments/twitter_timeline.py --h2 --output result/feed-h2
python scripts/experiments/twitter_timeline.py --recheck result/feed-pg --output result/feed-recheck
python scripts/experiments/twitter_timeline.py --report-only result/feed-h2 --output result/feed-report
```

The [experiment](../../scripts/experiments/twitter_timeline.py) runs eight plans at READ COMMITTED (RC) and REPEATABLE READ (RR) on each product. It checks the capture and final tables and runs the SI checks offline. Use `--recheck` for a new checker run or `--report-only` to rebuild the report in Python. Each `report.md` links to the differences. Product versions and history hashes appear in `results.json`.

## Read the results

- **Split** reads `f2` from `follows` for viewer 1, waits for the writer to commit and binds those exact IDs in `WHERE uid IN (...)`. The second query only reads tweets. A new follow cannot expand this parameter list.
- **Joined** repeats a LEFT JOIN over both tables, with the commit between queries. It records both the following set and the tweets. Author 5 initially has no posts. Losing this relationship changes the observed set even when the post IDs stay the same.

The table shows TimelineSnapshot verdicts. PolySI agrees where it can reconstruct the required dependencies. An asterisk marks a PolySI skip.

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

In `mixed` under H2 RR, `timeline_diff.json` shows `before=[103,102,101]`, `after=[103,101]`, `observed=[105,103,102,101]` and `visible_in_neither=[105]`. PostgreSQL RR returns the original timeline. Under RC both products see 105. With `joined` under RC, the reader sees the two different committed states, so SI still fails even though each result makes sense in isolation.

The split reader first touches the tweets table after the commit. The joined reader touches both tables before the commit. See [H2 statement dependencies](https://github.com/h2database/h2database/blob/version-2.2.222/h2/src/main/org/h2/engine/SessionLocal.java#L1532-L1570) and [PostgreSQL RR snapshots](https://www.postgresql.org/docs/16/transaction-iso.html#XACT-REPEATABLE-READ). An SI rejection alone does not establish a violation of the configured database isolation level.

## Inspect the CLI and evidence

Use JDK 11 and Maven with the native dependencies for PolySI.

```sh
mvn -B -DskipTests package
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --load-plan benchmarks/twitter-timeline/mixed.json
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar --execute-plan benchmarks/twitter-timeline/mixed.json benchmarks/twitter-timeline/h2.properties
java -jar target/DBTest-1.0-SNAPSHOT-shaded.jar benchmarks/twitter-timeline/offline.properties
java -cp target/DBTest-1.0-SNAPSHOT-shaded.jar regression.RegressionSuite benchmarks/regression --only timeline-
```

The [plan](../../src/main/java/generator/twitter/TimelinePlan.java) uses `twitter-timeline/v1`. Select `input.mode` of `split` or `joined`, an `author` from 2 through 5 and an `action` of `follow`, `unfollow`, `post`, `follow_post` or `unfollow_post`. Each relationship change must add an absent author or remove a present one. The [collector](../../src/main/java/collector/TimelineCollector.java) uses private tables on H2 or POSTGRES-SAVE. Inspect `capture.json` for SQL, isolation, `final_following` and `final_tweets` from an independent connection. Use `--collect-only` to defer checks. To import a capture, set `history.path` in a copy of the [offline configuration](../../benchmarks/twitter-timeline/offline.properties).

[TimelineSnapshot](../../src/main/java/checker/TimelineSnapshot.java) uses the [recorded schedule and rows](../../src/main/java/history/TimelineHistory.java). A's first read precedes the only writer, so the initial snapshot must explain both statements, including authors, bodies and ordering. Missing observations, changed parameters or unconfirmed writes and commits skip both checks. The difference file lists IDs for readability. The original history retains the full rows.

[PolySI](../../src/main/java/checker/PolySI/TimelineProjection.java) maps the following set to key 1 and each author's complete post list to keys 2–5. In `timeline_versions.txt`, 0 denotes the initial version and 1 the writer's version. In `mixed`, reading old membership and the new post creates an RW edge on key 1 and a WR edge on key 3 in the opposite direction. Unknown versions skip projection.

**\* Split post only.** When A sees a fresh post, TimelineSnapshot can use the observed order. PolySI skips these three cases. B only writes tweets and A first reads only membership, so the version graph alone cannot establish that A read before B committed. Reusing the bound IDs does not add another read of membership.

Fixed histories cover [mixed versions](../../benchmarks/regression/timeline-mixed/history.json), [a stable snapshot](../../benchmarks/regression/timeline-stable/history.json), [frozen parameters](../../benchmarks/regression/timeline-frozen/history.json) and [a silent author](../../benchmarks/regression/timeline-silent/history.json).
