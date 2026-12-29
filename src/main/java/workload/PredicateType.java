package workload;

import checker.Checker;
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
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** One typed binding per bounded workload. Collectors hold state and must be fresh per capture. */
public final class PredicateType<H extends PredicateHistory<?>, P extends PredicatePlan> {
    private interface Loader<H> { H load(Path path) throws IOException; }
    private interface Verify<H> { boolean apply(Checker<?, ?> checker, H history, Path archive); }

    private static final List<PredicateType<?, ?>> TYPES = List.of(
            new PredicateType<>(RangeHistory.TYPE, RangeHistory.class, RangeHistory::load,
                    RangePlan.class, RangeCollector::new, Checker::rangeLimitation, Checker::verifyRange,
                    "Two identical inclusive scans around one committed fresh insert, no other writers"),
            new PredicateType<>(DutyHistory.TYPE, DutyHistory.class, DutyHistory::load,
                    DutyPlan.class, DutyCollector::new, (checker, history) -> null, Checker::verifyDuty,
                    "Fixed shift, distinct conditional updates, complete counts and committed transactions only"),
            new PredicateType<>(TimelineHistory.TYPE, TimelineHistory.class, TimelineHistory::load,
                    TimelinePlan.class, TimelineCollector::new, Checker::timelineLimitation, Checker::verifyTimeline,
                    "Complete following and tweet lists, two reads around one committed change"),
            new PredicateType<>(AuctionHistory.TYPE, AuctionHistory.class, AuctionHistory::load,
                    AuctionPlan.class, AuctionCollector::new, Checker::auctionLimitation, Checker::verifyAuction,
                    "Fixed auctions, two reads around one committed StoreBid"),
            new PredicateType<>(BalanceHistory.TYPE, BalanceHistory.class, BalanceHistory::load,
                    BalancePlan.class, BalanceCollector::new, Checker::balanceLimitation, Checker::verifyBalance,
                    "Fixed named accounts, Balance reads around one committed Amalgamate"),
            new PredicateType<>(ScanHistory.TYPE, ScanHistory.class, ScanHistory::load,
                    ScanPlan.class, ScanCollector::new, Checker::scanLimitation, Checker::verifyScan,
                    "Repeated ascending scans around fresh inserts or an update and delete with optional same-key retries and an interleaved insert"),
            new PredicateType<>(StockLevelHistory.TYPE, StockLevelHistory.class, StockLevelHistory::load,
                    StockLevelPlan.class, StockLevelCollector::new, Checker::stockLimitation, Checker::verifyStockLevel,
                    "Fixed district and order lines, two Stock-Level reads around one committed stock writer"));

    public final String id;
    public final String assumption;
    private final Class<H> historyClass;
    private final Loader<H> loader;
    private final Class<P> planClass;
    private final Supplier<ScheduledCollector<P, ?>> collector;
    private final BiFunction<Checker<?, ?>, H, String> limitation;
    private final Verify<H> verify;

    private PredicateType(String id, Class<H> historyClass, Loader<H> loader,
                          Class<P> planClass, Supplier<ScheduledCollector<P, ?>> collector,
                          BiFunction<Checker<?, ?>, H, String> limitation, Verify<H> verify, String assumption) {
        this.id = id;
        this.historyClass = historyClass;
        this.loader = loader;
        this.planClass = planClass;
        this.collector = collector;
        this.limitation = limitation;
        this.verify = verify;
        this.assumption = assumption;
    }

    public static boolean handles(String id) {
        return TYPES.stream().anyMatch(type -> type.id.equalsIgnoreCase(id));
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

    public String limitation(Checker<?, ?> checker, PredicateHistory<?> history) {
        String reason = history.incompleteReason();
        return reason != null ? reason : limitation.apply(checker, historyClass.cast(history));
    }

    public boolean verify(Checker<?, ?> checker, PredicateHistory<?> history, Path archive) {
        return verify.apply(checker, historyClass.cast(history), archive);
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
