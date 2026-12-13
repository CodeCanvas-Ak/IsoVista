package checker;

import history.History;
import history.AuctionHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Exact SI oracle only for rubis-bid/v1. The first read precedes the only writer. */
public final class AuctionSnapshot implements Checker<Long, Long> {
    public static final String NAME = "AuctionSnapshot";

    public AuctionSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return AuctionHistory.TYPE.equals(type); }
    @Override public String auctionLimitation(AuctionHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyAuction(AuctionHistory history, Path archive) {
        return history.matchesSnapshot();
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
