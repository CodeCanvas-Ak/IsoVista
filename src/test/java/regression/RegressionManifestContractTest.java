package regression;

import checker.CheckerCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class RegressionManifestContractTest {
    // One explicit baseline protects both case IDs and individual checker verdicts.
    private static final Set<String> EXPECTED_CHECKS = Set.of(
            "balance-pair|BalanceSnapshot|BALANCE_SNAPSHOT_ISOLATION|reject",
            "balance-pair|PolySI|SNAPSHOT_ISOLATION|reject",
            "balance-split|BalanceSnapshot|BALANCE_SNAPSHOT_ISOLATION|reject",
            "balance-split|PolySI|SNAPSHOT_ISOLATION|reject",
            "balance-stable|BalanceSnapshot|BALANCE_SNAPSHOT_ISOLATION|accept",
            "balance-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-abort|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-abort|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-deadlock|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-deadlock|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-read-retry|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-read-retry|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-retry|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-retry|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-serial-spare|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-serial-spare|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-serial|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-serial|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-skew|PolySER|POLYSI_SERIALIZABLE|reject",
            "duty-skew|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-spare|PolySER|POLYSI_SERIALIZABLE|reject",
            "duty-spare|PolySI|SNAPSHOT_ISOLATION|accept",
            "duty-ydb-retry|PolySER|POLYSI_SERIALIZABLE|accept",
            "duty-ydb-retry|PolySI|SNAPSHOT_ISOLATION|accept",
            "elle-internal-read-reject|ELLE_TCC|ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY|reject",
            "elle-list-append-accept|ELLE_TCC|ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY|accept",
            "range-omitted|RangeSnapshot|RANGE_SNAPSHOT_ISOLATION|reject",
            "range-outside|RangeSnapshot|RANGE_SNAPSHOT_ISOLATION|accept",
            "range-outside|Viper|VIPER_SNAPSHOT_ISOLATION|accept",
            "range-phantom|RangeSnapshot|RANGE_SNAPSHOT_ISOLATION|reject",
            "range-phantom|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "range-stable|RangeSnapshot|RANGE_SNAPSHOT_ISOLATION|accept",
            "range-stable|Viper|VIPER_SNAPSHOT_ISOLATION|accept",
            "rubis-first|AuctionSnapshot|AUCTION_SNAPSHOT_ISOLATION|reject",
            "rubis-first|PolySI|SNAPSHOT_ISOLATION|reject",
            "rubis-mixed|AuctionSnapshot|AUCTION_SNAPSHOT_ISOLATION|reject",
            "rubis-mixed|PolySI|SNAPSHOT_ISOLATION|reject",
            "rubis-split|AuctionSnapshot|AUCTION_SNAPSHOT_ISOLATION|reject",
            "rubis-split|PolySI|SNAPSHOT_ISOLATION|reject",
            "rubis-stable|AuctionSnapshot|AUCTION_SNAPSHOT_ISOLATION|accept",
            "rubis-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "rubis-tie|AuctionSnapshot|AUCTION_SNAPSHOT_ISOLATION|reject",
            "rubis-tie|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-dual|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-dual|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-dual-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-dual-stable|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "scan-interleave-shift|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-interleave-shift|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-interleave-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-interleave-stable|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "scan-mutate-bc|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-mutate-bc|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-mutate-cb|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-mutate-cb|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "scan-retry-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-retry-stable|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "scan-retry-transient|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-retry-transient|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-shift|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-shift|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-stable|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "ser-pg-reject|PolySER|POLYSI_SERIALIZABLE|reject",
            "ser-pg-reject|SMT_SER|SERIALIZABLE|reject",
            "ser-valid-accept|PolySER|POLYSI_SERIALIZABLE|accept",
            "ser-valid-accept|SMT_SER|SERIALIZABLE|accept",
            "ser-write-skew|PolySER|POLYSI_SERIALIZABLE|reject",
            "ser-write-skew|PolySI|SNAPSHOT_ISOLATION|accept",
            "ser-write-skew|SMT_SER|SERIALIZABLE|reject",
            "ser-write-skew|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|accept",
            "ser-write-skew|Viper|VIPER_SNAPSHOT_ISOLATION|accept",
            "si-dgraph-reject|PolySI|SNAPSHOT_ISOLATION|reject",
            "si-dgraph-reject|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|reject",
            "si-dgraph-reject|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "si-long-accept|PolySI|SNAPSHOT_ISOLATION|accept",
            "si-long-accept|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|accept",
            "si-long-accept|Viper|VIPER_SNAPSHOT_ISOLATION|accept",
            "si-long-reject|PolySI|SNAPSHOT_ISOLATION|reject",
            "si-long-reject|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|reject",
            "si-long-reject|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "si-lost-update|PolySI|SNAPSHOT_ISOLATION|reject",
            "si-lost-update|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|reject",
            "si-lost-update|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "si-sparse-accept|SMT_SER|SERIALIZABLE|accept",
            "si-sparse-accept|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|accept",
            "si-valid-accept|PolySI|SNAPSHOT_ISOLATION|accept",
            "si-valid-accept|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|accept",
            "si-valid-accept|Viper|VIPER_SNAPSHOT_ISOLATION|accept",
            "si-write-chain|PolySI|SNAPSHOT_ISOLATION|reject",
            "si-write-chain-blind|PolySI|SNAPSHOT_ISOLATION|reject",
            "si-write-chain|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|reject",
            "si-write-chain-blind|SMT_SI|POLYSI+_SNAPSHOT_ISOLATION|reject",
            "si-write-chain|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "si-write-chain-blind|Viper|VIPER_SNAPSHOT_ISOLATION|reject",
            "stock-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "stock-stable|StockSnapshot|STOCK_SNAPSHOT_ISOLATION|accept",
            "stock-swap|PolySI|SNAPSHOT_ISOLATION|reject",
            "stock-swap|StockSnapshot|STOCK_SNAPSHOT_ISOLATION|reject",
            "tcc-valid-accept|C4|TRANSACTIONAL_CAUSAL_CONSISTENCY|accept",
            "tcc-yugabyte-reject|C4|TRANSACTIONAL_CAUSAL_CONSISTENCY|reject",
            "timeline-frozen|PolySI|SNAPSHOT_ISOLATION|accept",
            "timeline-frozen|TimelineSnapshot|TIMELINE_SNAPSHOT_ISOLATION|accept",
            "timeline-mixed|PolySI|SNAPSHOT_ISOLATION|reject",
            "timeline-mixed|TimelineSnapshot|TIMELINE_SNAPSHOT_ISOLATION|reject",
            "timeline-silent|PolySI|SNAPSHOT_ISOLATION|reject",
            "timeline-silent|TimelineSnapshot|TIMELINE_SNAPSHOT_ISOLATION|reject",
            "timeline-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "timeline-stable|TimelineSnapshot|TIMELINE_SNAPSHOT_ISOLATION|accept"
    );

    @Test
    void manifestMatchesExplicitCaseAndCheckBaseline() throws Exception {
        var ids = new HashSet<String>();
        var checks = new HashSet<String>();
        var verdicts = new HashMap<String, Set<String>>();
        try (var directories = Files.list(Path.of("benchmarks", "regression"))) {
            for (var dir : directories.filter(Files::isDirectory).sorted().collect(Collectors.toList())) {
                var manifest = dir.resolve("case.yaml");
                if (!Files.isRegularFile(manifest)) continue;
                var entry = RegressionSuite.loadCase(manifest);
                String id = entry.getId();
                assertFalse(id.isBlank(), manifest.toString());
                assertTrue(ids.add(id), "Duplicate case ID: " + id);
                assertTrue(Files.isRegularFile(dir.resolve(entry.getHistory())), id + " points to a missing history");
                assertFalse(entry.getChecks().isEmpty(), id + " has no checks");
                boolean rejects = false;
                for (var check : entry.getChecks()) {
                    var adapter = CheckerCatalog.require(check.getIsolation()).getChecker();
                    assertEquals(adapter, check.getChecker(), manifest.toString());
                    verdicts.computeIfAbsent(adapter, key -> new HashSet<>()).add(check.getVerdict());
                    if (Set.of("PolySI", "PolySER", "SMT_SI", "SMT_SER").contains(check.getChecker())) {
                        assertTrue(check.requiresOrEmpty().contains("native-monosat"), manifest.toString());
                    }
                    rejects |= "reject".equalsIgnoreCase(check.getVerdict());
                    String key = String.join("|", id, check.getChecker(), check.getIsolation(), check.getVerdict());
                    assertTrue(checks.add(key), "Duplicate check: " + key);
                }
                assertEquals(rejects, !entry.anomaliesOrEmpty().isEmpty(),
                        id + " must declare anomalies exactly when it expects a rejection");
            }
        }
        assertEquals(EXPECTED_CHECKS, checks, "Update the baseline only for intentional changes");
        // Several isolation configurations can share one adapter (e.g. C4).
        for (var row : new ObjectMapper().readValue(CheckerCatalog.toJson(), CheckerCatalog.Entry[].class)) {
            assertEquals(Set.of("accept", "reject"), verdicts.get(row.getChecker()),
                    "Missing positive or negative regression for " + row.getChecker());
        }
    }
}
