package generator;

import config.Config;
import util.HistoryFingerprint;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/** A fixed interleaving of JDBC transactions. */
public interface PredicatePlan extends ExecutionPlan {
    String historyType();
    String workloadType();

    default int sessionCount() { return 2; }

    /**
     * Planned logical transactions equal planned sessions for current predicate schedules (each
     * actor runs one logical transaction); execution attempts and retries are reported separately.
     * operations is unknown because predicates emit SQL/domain events rather than a fixed Operation list.
     */
    @Override
    default String summary() throws IOException {
        return String.format(Locale.ROOT, SUMMARY_FORMAT, HistoryFingerprint.sha256(bytes()),
                sessionCount(), sessionCount(), "unknown", attemptsSummary(), retriesSummary());
    }

    default String attemptsSummary() { return Integer.toString(sessionCount()); }

    default String retriesSummary() { return "0"; }
    default int historyIndex() { return 1; }
    default Long seed() { return null; }

    default void applyTo(Properties config) {
        config.setProperty(Config.HISTORY_TYPE, historyType());
        config.setProperty(Config.WORKLOAD_TYPE, workloadType());
        config.setProperty(Config.WORKLOAD_SESSION, Integer.toString(sessionCount()));
        config.setProperty(Config.WORKLOAD_TRANSACTION, "1");
        for (String key : List.of(Config.WORKLOAD_KEY, Config.WORKLOAD_OPERATION, Config.WORKLOAD_DISTRIBUTION,
                Config.WORKLOAD_SEED, Config.WORKLOAD_READ_PROPORTION)) config.remove(key);
    }
}
