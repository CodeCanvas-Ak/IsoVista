package workload;

import collector.ScheduledCollector;
import generator.PredicatePlan;
import collector.AuctionCollector;
import collector.BalanceCollector;
import collector.DutyCollector;
import collector.RangeCollector;
import collector.ScanCollector;
import collector.StockLevelCollector;
import collector.TimelineCollector;
import generator.RangePlan;
import generator.literature.DutyPlan;
import generator.rubis.AuctionPlan;
import generator.smallbank.BalancePlan;
import generator.tpcc.StockLevelPlan;
import generator.twitter.TimelinePlan;
import generator.ycsb.ScanPlan;
import history.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * Workload-side typed descriptor per bounded workload: how to capture, load and explain its plan.
 * Checker-specific limitations and verify entry points are NOT here; they live in HistoryAdapters
 * declared by each CheckerModule, so new workloads never widen the Checker interface.
 * Collectors hold state and must be fresh per capture.
 */
public final class PredicateType<H extends PredicateHistory<?>, P extends PredicatePlan> {
    private interface Loader<H> { H load(Path path) throws IOException; }

    private static final List<PredicateType<?, ?>> TYPES = List.of(
            new PredicateType<>(RangeHistory.TYPE, RangeHistory.class, "sql-range-insert", RangeHistory::load,
                    RangePlan.class, RangeCollector::new,
                    "Two identical inclusive scans around one committed fresh insert, no other writers"),
            new PredicateType<>(DutyHistory.TYPE, DutyHistory.class, DutyHistory.TYPE, DutyHistory::load,
                    DutyPlan.class, DutyCollector::new,
                    "Fixed shift, distinct conditional updates, complete counts and committed transactions only"),
            new PredicateType<>(TimelineHistory.TYPE, TimelineHistory.class, TimelineHistory.TYPE, TimelineHistory::load,
                    TimelinePlan.class, TimelineCollector::new,
                    "Complete following and tweet lists, two reads around one committed change"),
            new PredicateType<>(AuctionHistory.TYPE, AuctionHistory.class, AuctionHistory.TYPE, AuctionHistory::load,
                    AuctionPlan.class, AuctionCollector::new,
                    "Fixed auctions, two reads around one committed StoreBid"),
            new PredicateType<>(BalanceHistory.TYPE, BalanceHistory.class, BalanceHistory.TYPE, BalanceHistory::load,
                    BalancePlan.class, BalanceCollector::new,
                    "Fixed named accounts, Balance reads around one committed Amalgamate"),
            new PredicateType<>(ScanHistory.TYPE, ScanHistory.class, ScanHistory.TYPE, ScanHistory::load,
                    ScanPlan.class, ScanCollector::new,
                    "Repeated ascending scans around fresh inserts or an update and delete with optional same-key retries and an interleaved insert"),
            new PredicateType<>(StockLevelHistory.TYPE, StockLevelHistory.class, "tpcc-stock-level", StockLevelHistory::load,
                    StockLevelPlan.class, StockLevelCollector::new,
                    "Fixed district and order lines, two Stock-Level reads around one committed stock writer"));

    public final String id;
    public final String model;
    public final String assumption;
    private final Class<H> historyClass;
    private final Loader<H> loader;
    private final Class<P> planClass;
    private final Supplier<ScheduledCollector<P, ?>> collector;

    private PredicateType(String id, Class<H> historyClass, String model, Loader<H> loader,
                          Class<P> planClass, Supplier<ScheduledCollector<P, ?>> collector, String assumption) {
        this.id = id;
        this.model = model;
        this.historyClass = historyClass;
        this.loader = loader;
        this.planClass = planClass;
        this.collector = collector;
        this.assumption = assumption;
    }

    public static boolean handles(String id) {
        return TYPES.stream().anyMatch(type -> type.id.equalsIgnoreCase(id));
    }

    /** Resolve by regression case.yaml model name or format id; returns null for non-predicate models. */
    public static PredicateType<?, ?> forModel(String modelOrId) {
        if (modelOrId == null || modelOrId.isBlank()) return null;
        for (var type : TYPES) {
            if (type.model.equalsIgnoreCase(modelOrId) || type.id.equalsIgnoreCase(modelOrId)) return type;
        }
        return null;
    }

    /** Predicate assumption text for a format id, or null for non-predicate formats. */
    public static String assumptionOf(String id) {
        if (id == null) return null;
        for (var type : TYPES) {
            if (type.id.equalsIgnoreCase(id)) return type.assumption;
        }
        return null;
    }

    public static PredicateHistory<?> load(String id, Path path) throws IOException {
        for (var type : TYPES) {
            if (type.id.equalsIgnoreCase(id)) return type.loader.load(path);
        }
        throw new IOException("Unknown predicate history " + id);
    }

    public static PredicateType<?, ?> of(PredicateHistory<?> history) {
        return TYPES.stream().filter(type -> type.historyClass.isInstance(history)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unregistered history " + history.getClass()));
    }

    public static Map<String, Object> collect(Path root, Properties config, PredicatePlan plan, String file)
            throws Exception {
        for (var type : TYPES) {
            if (type.id.equals(plan.historyType()) && type.planClass.isInstance(plan)) {
                return type.capture(root, config, plan, file);
            }
        }
        throw new IllegalArgumentException("Unregistered predicate plan " + plan.getClass());
    }

    private Map<String, Object> capture(Path root, Properties config, PredicatePlan plan, String file)
            throws Exception {
        return collector.get().collect(root, config, planClass.cast(plan), file);
    }
}
