package generator;

import config.Config;
import java.util.List;
import java.util.Properties;

/** A fixed interleaving of JDBC transactions. */
public interface PredicatePlan extends ExecutionPlan {
    String historyType();
    String workloadType();

    default int sessionCount() { return 2; }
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
