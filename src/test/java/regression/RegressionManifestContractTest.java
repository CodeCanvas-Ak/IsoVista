package regression;

import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Manifest contract for benchmarks/regression (88 checks across explicit case IDs).
 * Adding or removing a regression case or check requires an explicit update to the
 * constants below so accidental deletions cannot silently shrink the regression suite.
 */
class RegressionManifestContractTest {
    private static final Set<String> EXPECTED_CASE_IDS = Set.of(
            "balance-pair",
            "balance-split",
            "balance-stable",
            "duty-abort",
            "duty-deadlock",
            "duty-read-retry",
            "duty-retry",
            "duty-serial",
            "duty-serial-spare",
            "duty-skew",
            "duty-spare",
            "duty-ydb-retry",
            "elle-internal-read-reject",
            "elle-list-append-accept",
            "range-omitted",
            "range-outside",
            "range-phantom",
            "range-stable",
            "rubis-first",
            "rubis-mixed",
            "rubis-split",
            "rubis-stable",
            "rubis-tie",
            "scan-shift",
            "scan-stable",
            "ser-pg-reject",
            "ser-valid-accept",
            "si-dgraph-reject",
            "si-long-accept",
            "si-long-reject",
            "si-lost-update",
            "si-sparse-accept",
            "si-valid-accept",
            "si-write-chain",
            "si-write-chain-blind",
            "stock-stable",
            "stock-swap",
            "tcc-valid-accept",
            "tcc-yugabyte-reject",
            "timeline-frozen",
            "timeline-mixed",
            "timeline-silent",
            "timeline-stable"
    );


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
            "scan-shift|PolySI|SNAPSHOT_ISOLATION|reject",
            "scan-shift|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|reject",
            "scan-stable|PolySI|SNAPSHOT_ISOLATION|accept",
            "scan-stable|ScanSnapshot|SCAN_SNAPSHOT_ISOLATION|accept",
            "ser-pg-reject|PolySER|POLYSI_SERIALIZABLE|reject",
            "ser-pg-reject|SMT_SER|SERIALIZABLE|reject",
            "ser-valid-accept|PolySER|POLYSI_SERIALIZABLE|accept",
            "ser-valid-accept|SMT_SER|SERIALIZABLE|accept",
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


    private static List<RegressionCase> loadAllCases() throws Exception {
        Path root = Path.of("benchmarks", "regression");
        assertTrue(Files.isDirectory(root), "benchmarks/regression directory is missing");
        List<RegressionCase> cases = new ArrayList<>();
        try (var stream = Files.list(root)) {
            for (Path dir : stream.filter(Files::isDirectory).sorted().collect(Collectors.toList())) {
                Path manifest = dir.resolve("case.yaml");
                if (Files.isRegularFile(manifest)) {
                    cases.add(RegressionSuite.loadCase(manifest));
                }
            }
        }
        return cases;
    }

    private static Set<String> idsOf(List<RegressionCase> cases) {
        return cases.stream().map(RegressionCase::getId).collect(Collectors.toCollection(HashSet::new));
    }

    private static List<String> tuplesOf(List<RegressionCase> cases) {
        List<String> tuples = new ArrayList<>();
        for (RegressionCase c : cases) {
            for (RegressionCheck check : c.getChecks()) {
                tuples.add(c.getId() + "|" + check.getChecker() + "|" + check.getIsolation() + "|" + check.getVerdict());
            }
        }
        return tuples;
    }

    static void assertMatchesBaseline(Set<String> actualIds, List<String> actualTuples) {
        Set<String> missingIds = new HashSet<>(EXPECTED_CASE_IDS);
        missingIds.removeAll(actualIds);
        Set<String> unexpectedIds = new HashSet<>(actualIds);
        unexpectedIds.removeAll(EXPECTED_CASE_IDS);
        assertTrue(missingIds.isEmpty() && unexpectedIds.isEmpty(),
                () -> "Regression case IDs changed. Missing: " + missingIds + ", unexpected: " + unexpectedIds
                        + ". If intentional, update EXPECTED_CASE_IDS explicitly.");

        Set<String> actualTupleSet = new HashSet<>(actualTuples);
        Set<String> missingChecks = new HashSet<>(EXPECTED_CHECKS);
        missingChecks.removeAll(actualTupleSet);
        Set<String> unexpectedChecks = new HashSet<>(actualTupleSet);
        unexpectedChecks.removeAll(EXPECTED_CHECKS);
        assertTrue(actualTuples.size() == EXPECTED_CHECKS.size() && missingChecks.isEmpty() && unexpectedChecks.isEmpty(),
                () -> "Regression check tuples changed (expected " + EXPECTED_CHECKS.size() + ", got " + actualTuples.size()
                        + "). Missing: " + missingChecks + ", unexpected: " + unexpectedChecks
                        + ". If intentional, update EXPECTED_CHECKS explicitly.");
    }

    @Test
    void manifestMatchesExplicitCaseAndCheckBaseline() throws Exception {
        List<RegressionCase> cases = loadAllCases();
        assertEquals(EXPECTED_CASE_IDS.size(), cases.size(), "number of case.yaml manifests differs from baseline");
        assertMatchesBaseline(idsOf(cases), tuplesOf(cases));
    }

    @Test
    void deletingOneCaseOrOneCheckFailsTheContract() {
        Set<String> ids = new HashSet<>(EXPECTED_CASE_IDS);
        String victimId = ids.iterator().next();
        Set<String> reducedIds = new HashSet<>(ids);
        reducedIds.remove(victimId);
        List<String> fullTuples = new ArrayList<>(EXPECTED_CHECKS);
        assertThrows(AssertionFailedError.class,
                () -> assertMatchesBaseline(reducedIds, fullTuples), "removing case " + victimId + " must fail");

        String victimTuple = fullTuples.remove(fullTuples.size() - 1);
        assertThrows(AssertionFailedError.class,
                () -> assertMatchesBaseline(new HashSet<>(EXPECTED_CASE_IDS), fullTuples),
                "removing check " + victimTuple + " must fail");
    }
}
