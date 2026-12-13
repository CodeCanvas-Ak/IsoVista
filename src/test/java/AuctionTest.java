import checker.AuctionSnapshot;
import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.AuctionCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.rubis.AuctionPlan;
import history.AuctionHistory;
import history.AuctionHistory.Bid;
import history.AuctionHistory.Item;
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

class AuctionTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/rubis-bid");

    private AuctionHistory fixture(String name) throws IOException {
        return AuctionHistory.load(Path.of("benchmarks/regression/rubis-" + name + "/history.json"));
    }

    private CheckerStatus check(AuctionHistory h, boolean poly) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return CheckerRunner.runPredicate(poly ? new PolySI<>(config) : new AuctionSnapshot(config),
                IsolationLevel.SNAPSHOT_ISOLATION, poly ? "SNAPSHOT_ISOLATION" : "AUCTION_SNAPSHOT_ISOLATION",
                h, "fixture", 0, temp).getStatus();
    }

    @Test
    void onlyFreshPositiveBidsInTheFixedPopulation() throws Exception {
        var path = ROOT.resolve("split.json");
        var plan = ExecutionPlan.load(path, HistoryFingerprint.sha256(path));
        assertArrayEquals(Files.readAllBytes(path), plan.bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(path, "0".repeat(64)));
        String json = Files.readString(path);
        for (String bad : List.of(json.replace("split", "invalid"), json.replace("\"id\": 5", "\"id\": 4"),
                json.replace("\"item\": 1", "\"item\": 4"), json.replace("2500", "0"),
                json.replace("2500", "10.2"), json.replace("\"readItem\": 1", "\"readItem\": 0"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> AuctionPlan.parse(bad.getBytes()));
        }
    }

    @Test
    void tiePreservesEarlierLeaderButIncrementsCount() throws Exception {
        var h = fixture("tie");
        assertEquals(new Item(1, 3, 2000, 12), h.initialItem());
        assertEquals(new Item(1, 4, 2000, 12), h.finalItem());
        assertEquals(h.finalItem(), h.difference().get("from_second_bids"));
        assertEquals(false, h.difference().get("first_item_matches_second_bids"));
        assertEquals(REJECT, check(h, false));
        assertEquals(ACCEPT, check(fixture("stable"), false));
    }

    @Test
    void equalAggregateDoesNotProveValidBidHistory() throws Exception {
        var h = fixture("stable");
        h.second().bids.set(0, new Bid(3, 1, 101, 1500));
        assertEquals(true, h.difference().get("first_item_matches_second_bids"));
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = fixture("stable");
        java.util.Collections.swap(h.second().bids, 0, 1);
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = fixture("first");
        h.second().items.set(0, new Item(3, 1, 1200, 99));
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
    }

    @Test
    void missingEvidenceIsNotAnEmptyAuction() throws Exception {
        for (boolean poly : List.of(false, true)) {
            var h = fixture("first");
            assertEquals(List.of(), h.first().bids);
            h.first().bids = null;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.events.remove(3);
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("tie");
            h.writer().items.set(0, new Item(1, 4, 2000, 14));
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("split");
            h.writer().updated = 0;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.second().bids.remove(0);
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("split");
            h.first().complete = false;
            assertEquals(SKIPPED, check(h, poly));
        }
        assertFalse(Files.exists(temp.resolve("auction_versions.txt")));
    }

    @Test
    void h2SplitAndJoinedReadsAcrossOneStoreBid() throws Exception {
        var config = new Properties();
        try (var in = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(in); }
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            for (String name : List.of("split", "tie", "raise", "lower", "first", "outside")) {
                var plan = (AuctionPlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var capture = new AuctionCollector().collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = AuctionHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean changed = !name.equals("outside") && (level.equals("READ_COMMITTED") || !plan.input().joined());
                    assertEquals(h.history(changed), h.second().bids);
                    if (plan.input().joined()) {
                        assertEquals(changed ? h.finalItem() : h.initialItem(), h.second().items.get(0));
                    }
                    assertEquals(changed ? REJECT : ACCEPT, check(h, false));
                    var summary = AuctionHistory.JSON.readTree(path.resolveSibling("capture.json").toFile());
                    assertEquals(5, summary.get("final_bids").size());
                    assertEquals(3, summary.get("final_items").size());
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertFalse(rs.next());
            }
        }
    }
}
