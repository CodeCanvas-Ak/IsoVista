package checker;

import history.History;
import history.RangeHistory;
import history.PredicateHistory;
import history.TimelineHistory;
import history.DutyHistory;
import history.AuctionHistory;
import history.BalanceHistory;
import history.ScanHistory;
import history.StockLevelHistory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

public interface Checker<KeyType, ValType> {
    /**
     * Verify a history.
     *
     * @param history the history to verify
     * @return true if the history is valid, false otherwise
     */
    boolean verify(History<KeyType, ValType> history);

    default boolean verifyDuty(DutyHistory history, Path archive) {
        throw new UnsupportedOperationException("No doctor duty adapter");
    }

    default String timelineLimitation(TimelineHistory history) {
        return "checker does not support Twitter timelines";
    }

    default boolean verifyTimeline(TimelineHistory history, Path archive) {
        throw new UnsupportedOperationException("No Twitter timeline adapter");
    }

    default String auctionLimitation(AuctionHistory history) {
        return "checker does not support RUBiS bids";
    }

    default boolean verifyAuction(AuctionHistory history, Path archive) {
        throw new UnsupportedOperationException("No RUBiS bid adapter");
    }

    default String balanceLimitation(BalanceHistory history) {
        return "checker does not support SmallBank balances";
    }

    default boolean verifyBalance(BalanceHistory history, Path archive) {
        throw new UnsupportedOperationException("No SmallBank Balance adapter");
    }

    default String scanLimitation(ScanHistory history) {
        return "checker does not support YCSB scans";
    }

    default boolean verifyScan(ScanHistory history, Path archive) {
        throw new UnsupportedOperationException("No YCSB Scan adapter");
    }

    default String stockLimitation(StockLevelHistory history) {
        return "checker does not support Stock-Level histories";
    }

    default boolean verifyStockLevel(StockLevelHistory history, Path archive) {
        throw new UnsupportedOperationException("No Stock-Level adapter");
    }

    default String rangeLimitation(RangeHistory history) {
        return "checker does not support range histories";
    }

    default boolean verifyRange(RangeHistory history, Path archive) {
        throw new UnsupportedOperationException("No range adapter");
    }

    /**
     * Outputs a dot file to the given path.
     *
     * @param  path  the path where the dot file will be outputted
     */
    void outputDotFile(String path);

    /**
     * Retrieves profile information.
     *
     * @return         Profile information as a map with tags as keys and time(ms) as values
     */
    Map<String, Long> getProfileInfo();

    /**
     * Whether this checker can consume the given history type. A checker that only
     * supports a subset must override this, so the runner records {@code skipped}
     * instead of turning an incompatible input into a verification failure.
     */
    default boolean supportsHistoryType(String historyType) {
        return !PredicateHistory.handles(historyType);
    }

    /**
     * Format of the archived counterexample: {@code dot}, {@code svg} or {@code none}.
     */
    default String counterexampleFormat() {
        return "dot";
    }

    /**
     * Archives the counterexample of the last verification into the given directory.
     *
     * @param directory directory that receives the counterexample artifact
     */
    default void outputCounterexample(String directory) {
        outputDotFile(Paths.get(directory, "conflict.dot").toString());
    }
}
