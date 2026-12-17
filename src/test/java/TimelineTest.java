import checker.TimelineSnapshot;
import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.TimelineCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.twitter.TimelinePlan;
import history.TimelineHistory;
import history.TimelineHistory.Tweet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static checker.result.CheckerStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class TimelineTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/twitter-timeline");

    private TimelineHistory fixture(String name) throws IOException {
        return TimelineHistory.load(Path.of("benchmarks/regression/timeline-" + name + "/history.json"));
    }

    private CheckerStatus check(TimelineHistory h, boolean poly) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return CheckerRunner.runPredicate(poly ? new PolySI<>(config) : new TimelineSnapshot(config),
                IsolationLevel.SNAPSHOT_ISOLATION, poly ? "SNAPSHOT_ISOLATION" : "TIMELINE_SNAPSHOT_ISOLATION",
                h, "fixture", 0, temp).getStatus();
    }

    @Test
    void plansRequireRealGraphTransitions() throws Exception {
        var path = ROOT.resolve("mixed.json");
        var plan = ExecutionPlan.load(path, HistoryFingerprint.sha256(path));
        assertArrayEquals(Files.readAllBytes(path), plan.bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(path, "0".repeat(64)));
        String json = Files.readString(path);
        for (String bad : List.of(json.replace("split", "unknown"), json.replace("unfollow_post", "follow"),
                json.replace("unfollow_post", "delete"), json.replace("3", "4"),
                json.replace("3", "3.5"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> TimelinePlan.parse(bad.getBytes()));
        }
    }

    @Test
    void aNewPostCanBeAbsentFromBothCommittedTimelines() throws Exception {
        var h = fixture("mixed");
        var diff = h.difference();
        assertEquals(List.of(103, 102, 101), diff.get("before"));
        assertEquals(List.of(103, 101), diff.get("after"));
        assertEquals(List.of(105, 103, 102, 101), diff.get("observed"));
        assertEquals(List.of(105), diff.get("visible_in_neither"));
        assertEquals(REJECT, check(h, false));
        assertEquals(ACCEPT, check(fixture("stable"), false));
        assertEquals(ACCEPT, check(fixture("frozen"), false));
    }

    @Test
    void leftJoinPreservesAuthorsWithoutPosts() throws Exception {
        var h = fixture("silent");
        assertEquals(h.first().tweets, h.second().tweets);
        assertEquals(List.of(2, 3, 5), h.first().following);
        assertEquals(List.of(2, 3), h.second().following);
        assertEquals(REJECT, check(h, false));
    }

    @Test
    void incompatibleContentOrOrderCannotBeProjected() throws Exception {
        var h = fixture("stable");
        h.second().tweets.set(0, new Tweet(103, 2, "wrong"));
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = fixture("stable");
        java.util.Collections.swap(h.second().tweets, 0, 1);
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
    }

    @Test
    void verifyActualBindingsAndCommitEvidence() throws Exception {
        for (boolean poly : List.of(false, true)) {
            var h = fixture("mixed");
            h.second().bound = h.writer().following;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.second().tweets.remove(0);
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("mixed");
            h.writer().posts = 0;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("mixed");
            h.writer().tweets.remove(0);
            h.writer().tweetCount--;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.events.remove(3);
            assertEquals(SKIPPED, check(h, poly));
        }
        assertFalse(Files.exists(temp.resolve("timeline_versions.txt")));
    }

    @Test
    void h2UsesBoundAuthorsAndAuditsTheCommittedTables() throws Exception {
        var config = new Properties();
        try (var in = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(in); }
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            for (String name : List.of("mixed", "joined", "follow", "silent", "post", "outside", "frozen", "split-post")) {
                var plan = (TimelinePlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var capture = new TimelineCollector().collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = TimelineHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean changed = !List.of("outside", "frozen").contains(name)
                            && (level.equals("READ_COMMITTED") || !plan.input().joined());
                    assertEquals(changed ? REJECT : ACCEPT, check(h, false), name + level);
                    assertEquals(name.equals("mixed") ? List.of(105) : List.of(), h.difference().get("visible_in_neither"));
                    if (!plan.input().joined()) assertEquals(h.first().following, h.second().bound);
                    if (name.equals("split-post")) assertEquals(SKIPPED, check(h, true));
                    var summary = TimelineHistory.JSON.readTree(path.resolveSibling("capture.json").toFile());
                    assertEquals(plan.input().finalFollowing().size(), summary.get("final_following").size());
                    assertEquals(plan.input().finalTweets().size(), summary.get("final_tweets").size());
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertFalse(rs.next());
            }
        }
    }
}
