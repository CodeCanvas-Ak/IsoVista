package checker.PolySI;

import checker.Checker;
import checker.IsolationLevel;
import checker.PolySI.verifier.Pruning;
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
    private final Boolean noPruning = false;

    private final Boolean noCoalescing = false;

    private final Boolean dotOutput = true;

    private final Profiler profiler = Profiler.getInstance();

    private SIVerifier verifier;

    public static final String NAME = "PolySI";
    public static IsolationLevel ISOLATION_LEVEL;

    private final Properties config;

    public PolySI(Properties config) {
        this.config = config;
        ISOLATION_LEVEL = IsolationLevel.valueOf(config.getProperty(Config.CHECKER_ISOLATION));
        assert ISOLATION_LEVEL == IsolationLevel.SNAPSHOT_ISOLATION;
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
        Pruning.setEnablePruning(!noPruning);
        SIVerifier.setCoalesceConstraints(!noCoalescing);

        boolean elleHistory = "elle".equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE));
        var input = elleHistory ? history.withElleInitialization() : history;

        profiler.startTick("ENTIRE_EXPERIMENT");
        verifier = new SIVerifier<>(input, elleHistory);
        var pass = verifier.audit();
        profiler.endTick("ENTIRE_EXPERIMENT");

        return pass;
    }

    @Override
    public void outputDotFile(String path) {
        verifier.outputDotFile(path);
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return verifier.getStageTime();
    }

}
