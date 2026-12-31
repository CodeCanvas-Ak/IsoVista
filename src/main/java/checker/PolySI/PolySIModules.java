package checker.PolySI;

import checker.CheckerModule;
import checker.HistoryAdapter;
import history.AuctionHistory;
import history.BalanceHistory;
import history.DutyHistory;
import history.History;
import history.ScanHistory;
import history.StockLevelHistory;
import history.TimelineHistory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Explicit code modules for the in-JVM solver adapters in package checker.PolySI.
 * Kept in this package so adapters can call package-private projections and audit methods
 * directly; loading this class does not initialize the solver classes.
 */
public final class PolySIModules {
    private PolySIModules() {}

    public static List<CheckerModule> all() {
        List<CheckerModule> modules = new ArrayList<>();
        modules.add(polySI());
        modules.add(polySER());
        return List.copyOf(modules);
    }

    public static CheckerModule polySI() {
        Map<String, HistoryAdapter<?, ?>> formats = new LinkedHashMap<>();
        formats.put("text", registerAdapter());
        formats.put("elle", registerAdapter());
        formats.put(DutyHistory.TYPE, HistoryAdapter.of(DutyHistory.class, PolySI.class,
                (c, h, ctx) -> c.audit(DutyProjection.registers(h, ctx.getArchive()))));
        formats.put(TimelineHistory.TYPE, HistoryAdapter.limited(TimelineHistory.class, PolySI.class,
                TimelineProjection::limitation,
                (c, h, ctx) -> c.audit(TimelineProjection.registers(h, ctx.getArchive()))));
        formats.put(AuctionHistory.TYPE, HistoryAdapter.limited(AuctionHistory.class, PolySI.class,
                AuctionProjection::limitation,
                (c, h, ctx) -> c.audit(AuctionProjection.registers(h, ctx.getArchive()))));
        formats.put(BalanceHistory.TYPE, HistoryAdapter.limited(BalanceHistory.class, PolySI.class,
                BalanceProjection::limitation,
                (c, h, ctx) -> c.audit(BalanceProjection.registers(h, ctx.getArchive()))));
        formats.put(ScanHistory.TYPE, HistoryAdapter.limited(ScanHistory.class, PolySI.class,
                ScanProjection::limitation,
                (c, h, ctx) -> c.audit(ScanProjection.registers(h, ctx.getArchive()))));
        formats.put(StockLevelHistory.TYPE, HistoryAdapter.limited(StockLevelHistory.class, PolySI.class,
                StockProjection::limitation,
                (c, h, ctx) -> c.audit(StockProjection.registers(h, ctx.getArchive()))));
        return new CheckerModule(PolySI.NAME, PolySI.class, p -> new PolySI<Long, Long>(p), formats);
    }

    public static CheckerModule polySER() {
        Map<String, HistoryAdapter<?, ?>> formats = new LinkedHashMap<>();
        formats.put("text", HistoryAdapter.<PolySER, History>of(History.class, PolySER.class,
                (c, h, ctx) -> c.verify(h)));
        formats.put(DutyHistory.TYPE, HistoryAdapter.of(DutyHistory.class, PolySER.class,
                (c, h, ctx) -> c.audit(DutyProjection.registers(h, ctx.getArchive()))));
        return new CheckerModule(PolySER.NAME, PolySER.class, p -> new PolySER<Long, Long>(p), formats);
    }

    private static HistoryAdapter<?, ?> registerAdapter() {
        return HistoryAdapter.<PolySI, History>of(History.class, PolySI.class, (c, h, ctx) -> c.verify(h));
    }
}
