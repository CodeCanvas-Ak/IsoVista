package checker;

import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import history.History;
import history.Operation;
import org.junit.jupiter.api.Test;
import util.ConfigParser;
import util.Profiler;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class CheckerCatalogTest {
    @Test
    void explicitImplementationListMatchesClasspathScan() {
        var scanned = CheckerCatalog.index(new org.reflections.Reflections("checker").getSubTypesOf(Checker.class));
        assertEquals(scanned, CheckerCatalog.implementations());
        assertEquals(CheckerCatalog.IMPLEMENTATION_TYPES.size(), scanned.size(),
                "explicit IMPLEMENTATION_TYPES must list each concrete checker class once");
    }

    @Test
    void legacyKeysLabelsAndImplementationsStayAligned() throws Exception {
        String[][] expected = {
                {"READ_COMMITTED", "C4", "READ_COMMITTED", "RC"},
                {"REPEATABLE_READ", "C4", "REPEATABLE_READ", "RR"},
                {"READ_ATOMICITY", "C4", "READ_ATOMICITY", "RA"},
                {"TRANSACTIONAL_CAUSAL_CONSISTENCY", "C4", "CAUSAL_CONSISTENCY", "TCC"},
                {"SNAPSHOT_ISOLATION", "PolySI", "SNAPSHOT_ISOLATION", "PolySI"},
                {"SERIALIZABLE", "SMT_SER", "SERIALIZABLE", "SER"},
                {"POLYSI+_SNAPSHOT_ISOLATION", "SMT_SI", "SNAPSHOT_ISOLATION", "PolySI+"},
                {"VIPER_SNAPSHOT_ISOLATION", "Viper", "SNAPSHOT_ISOLATION", "Viper"},
                {"TIMELINE_SNAPSHOT_ISOLATION", "TimelineSnapshot", "SNAPSHOT_ISOLATION", "TimelineSI"},
                {"AUCTION_SNAPSHOT_ISOLATION", "AuctionSnapshot", "SNAPSHOT_ISOLATION", "AuctionSI"},
                {"BALANCE_SNAPSHOT_ISOLATION", "BalanceSnapshot", "SNAPSHOT_ISOLATION", "BalanceSI"},
                {"SCAN_SNAPSHOT_ISOLATION", "ScanSnapshot", "SNAPSHOT_ISOLATION", "ScanSI"},
                {"STOCK_SNAPSHOT_ISOLATION", "StockSnapshot", "SNAPSHOT_ISOLATION", "StockSI"},
                {"RANGE_SNAPSHOT_ISOLATION", "RangeSnapshot", "SNAPSHOT_ISOLATION", "RangeSI"},
                {"ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY", "ELLE_TCC", "CAUSAL_CONSISTENCY", "ELLE_TCC"},
                {"POLYSI_SERIALIZABLE", "PolySER", "SERIALIZABLE", "PolySER"}
        };
        assertEquals(expected.length, new ObjectMapper().readTree(CheckerCatalog.toJson()).size());
        for (String[] row : expected) {
            var resolved = ConfigParser.parseIsolationConfig(row[0]);
            assertEquals(row[1], resolved.getLeft());
            assertEquals(row[2], resolved.getRight().name());
            assertEquals(row[3], ConfigParser.getCheckerIsolationAbbreviation(row[0]));
            var type = CheckerCatalog.implementation(row[0]);
            assertEquals(row[1], type.getDeclaredField("NAME").get(null));
            var config = new Properties();
            config.setProperty(Config.CHECKER_ISOLATION, row[2]);
            config.setProperty(Config.ELLE_PLOT, "false");
            var checker = type.getConstructor(Properties.class).newInstance(config);
            var entry = CheckerCatalog.require(row[0]);
            for (String format : List.of("text", "elle", "range", "stock-level", "ycsb-scan", "smallbank-balance", "rubis-bid", "twitter-timeline", "doctor-duty")) {
                assertEquals(entry.getFormats().contains(format), checker.supportsHistoryType(format), row[0]);
            }
            assertTrue(entry.getCounterexamples().contains(checker.counterexampleFormat()), row[0]);
        }
        assertEquals("custom", ConfigParser.getCheckerIsolationAbbreviation("custom"));
        assertThrows(IllegalArgumentException.class, () -> ConfigParser.parseIsolationConfig("PolySI+"));
    }

    @Test
    void invalidConfigurationsFailBeforeExecution() throws Exception {
        var mapper = new ObjectMapper();
        var entry = mapper.readTree(CheckerCatalog.toJson()).get(0);
        String duplicate = "[" + entry + "," + entry + "]";
        assertThrows(IllegalArgumentException.class, () -> parse(duplicate));
        String invalid = "[" + entry.toString().replace("\"registerComparison\":false", "\"registerComparison\":true") + "]";
        assertThrows(IllegalArgumentException.class, () -> parse(invalid));
        assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.index(List.of()));
        var poly = CheckerCatalog.implementation("SNAPSHOT_ISOLATION");
        var error = assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.index(List.of(poly, poly)));
        assertTrue(error.getMessage().contains("Duplicate checker PolySI"));
    }

    @Test
    void serialAdapterDistinguishesUnsupportedAndAmbiguousInput() {
        String key = "POLYSI_SERIALIZABLE";
        var type = CheckerCatalog.implementation(key);
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        var history = new History<Long, Long>();
        var transaction = history.addTransaction(history.addSession(1), 1);
        history.addOperation(transaction, Operation.Type.WRITE, 1L, 2L);
        history.addOperation(transaction, Operation.Type.WRITE, 1L, 2L);
        assertEquals(CheckerStatus.SKIPPED, CheckerRunner.run(type, IsolationLevel.SERIALIZABLE,
                key, config, history, "elle", "abc", 0).getStatus());
        var profiler = Profiler.getInstance();
        int construction = profiler.getCounter("ONESHOT_CONS");
        int consistency = profiler.getCounter("SER_VERIFY_INT");
        var failed = CheckerRunner.run(type, IsolationLevel.SERIALIZABLE,
                key, config, history, "text", "abc", 0);
        assertEquals(CheckerStatus.ERROR, failed.getStatus());
        assertTrue(failed.getError().contains("unique write values"));
        assertEquals(consistency + 1, profiler.getCounter("SER_VERIFY_INT"));
        assertEquals(construction + 1, profiler.getCounter("ONESHOT_CONS"));
    }

    private static void parse(String json) throws Exception {
        CheckerCatalog.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}
