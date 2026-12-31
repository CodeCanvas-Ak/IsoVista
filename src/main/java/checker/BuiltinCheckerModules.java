package checker;

import checker.C4.C4;
import checker.PolySI.PolySIModules;
import checker.VeriStrong_SER.SMTCheckerSER;
import checker.VeriStrong_SI.SMTCheckerSI;
import checker.Viper.Viper;
import checker.elle.Elle;
import history.AuctionHistory;
import history.BalanceHistory;
import history.History;
import history.RangeHistory;
import history.ScanHistory;
import history.StockLevelHistory;
import history.TimelineHistory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit class-literal list of the 13 built-in checker modules. No classpath scanning and
 * no static initialization of checker implementations when listing catalog metadata.
 */
public final class BuiltinCheckerModules {
    private BuiltinCheckerModules() {}

    public static List<CheckerModule> all() {
        List<CheckerModule> modules = new ArrayList<>();
        modules.add(new CheckerModule(C4.NAME, C4.class, p -> new C4<>(p), registerFormats(C4.class, "text", "elle")));
        modules.addAll(PolySIModules.all());
        modules.add(new CheckerModule(SMTCheckerSI.NAME, SMTCheckerSI.class,
                p -> new SMTCheckerSI<Long, Long>(p), registerFormats(SMTCheckerSI.class, "text", "elle")));
        modules.add(new CheckerModule(SMTCheckerSER.NAME, SMTCheckerSER.class,
                p -> new SMTCheckerSER<Long, Long>(p), registerFormats(SMTCheckerSER.class, "text", "elle")));
        modules.add(new CheckerModule(Viper.NAME, Viper.class, p -> new Viper<Long, Long>(p), formats(
                f("text", adapterForHistory(Viper.class)),
                f(RangeHistory.TYPE, HistoryAdapter.limited(RangeHistory.class, Viper.class,
                        RangeHistory::viperLimitation, (c, h, ctx) -> c.verifyRange(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(Elle.NAME, Elle.class, p -> new Elle<Object, Object>(p),
                formats(f("elle", adapterForHistory(Elle.class)))));
        modules.add(new CheckerModule(ScanSnapshot.NAME, ScanSnapshot.class, p -> new ScanSnapshot(p), formats(
                f(ScanHistory.TYPE, HistoryAdapter.of(ScanHistory.class, ScanSnapshot.class,
                        (c, h, ctx) -> c.verifyScan(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(BalanceSnapshot.NAME, BalanceSnapshot.class, p -> new BalanceSnapshot(p), formats(
                f(BalanceHistory.TYPE, HistoryAdapter.of(BalanceHistory.class, BalanceSnapshot.class,
                        (c, h, ctx) -> c.verifyBalance(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(TimelineSnapshot.NAME, TimelineSnapshot.class, p -> new TimelineSnapshot(p), formats(
                f(TimelineHistory.TYPE, HistoryAdapter.of(TimelineHistory.class, TimelineSnapshot.class,
                        (c, h, ctx) -> c.verifyTimeline(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(AuctionSnapshot.NAME, AuctionSnapshot.class, p -> new AuctionSnapshot(p), formats(
                f(AuctionHistory.TYPE, HistoryAdapter.of(AuctionHistory.class, AuctionSnapshot.class,
                        (c, h, ctx) -> c.verifyAuction(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(StockSnapshot.NAME, StockSnapshot.class, p -> new StockSnapshot(p), formats(
                f(StockLevelHistory.TYPE, HistoryAdapter.of(StockLevelHistory.class, StockSnapshot.class,
                        (c, h, ctx) -> c.verifyStockLevel(h, ctx.getArchive()))))));
        modules.add(new CheckerModule(RangeSnapshot.NAME, RangeSnapshot.class, p -> new RangeSnapshot(p), formats(
                f(RangeHistory.TYPE, HistoryAdapter.of(RangeHistory.class, RangeSnapshot.class,
                        (c, h, ctx) -> c.verifyRange(h, ctx.getArchive()))))));
        return List.copyOf(modules);
    }

    private static <C extends Checker> Map<String, HistoryAdapter<?, ?>> registerFormats(Class<C> type, String... names) {
        Map<String, HistoryAdapter<?, ?>> map = new LinkedHashMap<>();
        for (String name : names) {
            map.put(name, adapterForHistory(type));
        }
        return map;
    }

    private static <C extends Checker> HistoryAdapter<?, ?> adapterForHistory(Class<C> type) {
        return HistoryAdapter.<C, History>of(History.class, type, (c, h, ctx) -> c.verify(h));
    }

    @SafeVarargs
    private static Map<String, HistoryAdapter<?, ?>> formats(Map.Entry<String, HistoryAdapter<?, ?>>... entries) {
        Map<String, HistoryAdapter<?, ?>> map = new LinkedHashMap<>();
        for (Map.Entry<String, HistoryAdapter<?, ?>> entry : entries) {
            map.put(entry.getKey(), entry.getValue());
        }
        return map;
    }

    private static Map.Entry<String, HistoryAdapter<?, ?>> f(String name, HistoryAdapter<?, ?> adapter) {
        return Map.entry(name, adapter);
    }
}
