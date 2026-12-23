package checker.PolySI;

import checker.Checker;
import checker.IsolationLevel;
import checker.PolySI.verifier.SIVerifier;
import config.Config;
import history.History;
import history.TimelineHistory;
import history.DutyHistory;
import history.AuctionHistory;
import history.BalanceHistory;
import history.ScanHistory;
import history.StockLevelHistory;
import util.Profiler;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

public class PolySI<VarType, ValType> implements Checker<VarType, ValType> {
    private final Profiler profiler = Profiler.getInstance();

    private SIVerifier verifier;

    public static final String NAME = "PolySI";

    private final Properties config;

    public PolySI(Properties config) {
        this.config = config;
        var isolation = IsolationLevel.valueOf(config.getProperty(Config.CHECKER_ISOLATION));
        if (isolation != IsolationLevel.SNAPSHOT_ISOLATION) {
            throw new IllegalArgumentException("PolySI requires SNAPSHOT_ISOLATION");
        }
    }

    /** Constructor configuration of this instance (used to configure isolated worker instances). */
    public Properties getConfig() {
        return config;
    }

    @Override
    public boolean verify(History<VarType, ValType> history) {
        return audit(history);
    }

    @Override
    public boolean supportsHistoryType(String type) {
        return StockLevelHistory.TYPE.equals(type) || ScanHistory.TYPE.equals(type)
                || AuctionHistory.TYPE.equals(type) || BalanceHistory.TYPE.equals(type)
                || DutyHistory.TYPE.equals(type) || TimelineHistory.TYPE.equals(type) || Checker.super.supportsHistoryType(type);
    }

    @Override
    public boolean verifyDuty(DutyHistory history, Path archive) {
        return audit(DutyProjection.registers(history, archive));
    }

    @Override
    public String timelineLimitation(TimelineHistory history) {
        return TimelineProjection.limitation(history);
    }

    @Override
    public boolean verifyTimeline(TimelineHistory history, Path archive) {
        return audit(TimelineProjection.registers(history, archive));
    }

    @Override
    public String auctionLimitation(AuctionHistory history) {
        return AuctionProjection.limitation(history);
    }

    @Override
    public boolean verifyAuction(AuctionHistory history, Path archive) {
        return audit(AuctionProjection.registers(history, archive));
    }

    @Override
    public String balanceLimitation(BalanceHistory history) {
        return BalanceProjection.limitation(history);
    }

    @Override
    public boolean verifyBalance(BalanceHistory history, Path archive) {
        return audit(BalanceProjection.registers(history, archive));
    }

    @Override
    public String scanLimitation(ScanHistory history) {
        return ScanProjection.limitation(history);
    }

    @Override
    public boolean verifyScan(ScanHistory history, Path archive) {
        return audit(ScanProjection.registers(history, archive));
    }

    @Override
    public String stockLimitation(StockLevelHistory history) {
        return StockProjection.limitation(history);
    }

    @Override
    public boolean verifyStockLevel(StockLevelHistory history, Path archive) {
        return audit(StockProjection.registers(history, archive));
    }

    private <K, V> boolean audit(History<K, V> history) {
        verifier = null;

        boolean elleHistory = "elle".equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE));
        var input = elleHistory ? history.withElleInitialization() : history;

        profiler.startTick("ENTIRE_EXPERIMENT");
        verifier = new SIVerifier<>(input, elleHistory);
        try {
            return verifier.audit();
        } finally {
            profiler.endTick("ENTIRE_EXPERIMENT");
        }
    }

    @Override
    public void outputDotFile(String path) {
        verifier.outputDotFile(path);
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return verifier == null || verifier.getStageTime() == null ? Map.of() : verifier.getStageTime();
    }

}
