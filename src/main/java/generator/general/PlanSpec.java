package generator.general;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import config.Config;
import lombok.Value;
import util.HistoryFingerprint;

import java.beans.ConstructorProperties;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;

/** Resolved parameters for one scan point. Batch size and execution settings never enter the seed. */
@Value
@JsonPropertyOrder({"sessions", "transactions", "operations", "readRatio", "keys", "distribution", "seed", "workload", "sampling"})
public class PlanSpec {
    static final String TEMPLATE = "rw-register/v1";
    static final String GENERATOR = "general/v1";
    static final double ZIPF_EXPONENT = 1.5;
    static final double HOT_FRACTION = 0.2;

    int sessions;
    int transactions;
    int operations;
    double readRatio;
    int keys;
    String distribution;
    long seed;
    // Omit this discriminator for the original register format to preserve existing plan bytes.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    String workload;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    String sampling;

    String generator() {
        return sampling == null ? GENERATOR : "general/v2";
    }

    public PlanSpec(int sessions, int transactions, int operations, double readRatio, int keys,
                    String distribution, long seed) {
        this(sessions, transactions, operations, readRatio, keys, distribution, seed, null);
    }

    String template() {
        return workload == null ? TEMPLATE : "ycsb/v1";
    }

    public PlanSpec(int sessions, int transactions, int operations, double readRatio, int keys,
                    String distribution, long seed, String workload) {
        this(sessions, transactions, operations, readRatio, keys, distribution, seed, workload, null);
    }

    @ConstructorProperties({"sessions", "transactions", "operations", "readRatio", "keys", "distribution", "seed", "workload", "sampling"})
    public PlanSpec(int sessions, int transactions, int operations, double readRatio, int keys,
                    String distribution, long seed, String workload, String sampling) {
        if (sampling != null && !"split".equals(sampling)) {
            throw new IllegalArgumentException("Unknown workload.sampling: " + sampling);
        }
        this.sampling = sampling;
        if (workload != null && (!"ycsb".equals(workload) || operations != 1)) {
            throw new IllegalArgumentException("YCSB requires one read or update per transaction");
        }
        this.workload = workload;
        if (sessions <= 0 || transactions <= 0 || operations <= 0 || keys <= 0) {
            throw new IllegalArgumentException("Session, transaction, operation and key counts must be positive");
        }
        try {
            Math.multiplyExact(Math.multiplyExact(sessions, transactions), operations);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Too many operations in one plan", overflow);
        }
        if (!Double.isFinite(readRatio) || readRatio < 0 || readRatio > 1) {
            throw new IllegalArgumentException("Read proportion must be in [0,1]");
        }
        this.sessions = sessions;
        this.transactions = transactions;
        this.operations = operations;
        this.readRatio = readRatio == 0 ? 0 : readRatio;
        this.keys = keys;
        if (distribution == null) throw new IllegalArgumentException("Missing workload.distribution");
        this.distribution = distribution.toLowerCase(Locale.ROOT);
        if (!java.util.Set.of("uniform", "zipf", "hotspot").contains(this.distribution)) {
            throw new IllegalArgumentException("Unknown key distribution: " + distribution);
        }
        this.seed = seed;
    }

    public static PlanSpec from(Properties config) {
        String type = config.getProperty(Config.WORKLOAD_TYPE, "general").toLowerCase(Locale.ROOT);
        if (!"general".equals(type) && !"ycsb".equals(type)) {
            throw new IllegalArgumentException("Unsupported register workload: " + type);
        }
        return new PlanSpec(Integer.parseInt(config.getProperty(Config.WORKLOAD_SESSION)),
                Integer.parseInt(config.getProperty(Config.WORKLOAD_TRANSACTION)),
                Integer.parseInt(config.getProperty(Config.WORKLOAD_OPERATION)),
                Double.parseDouble(config.getProperty(Config.WORKLOAD_READ_PROPORTION, "NaN")),
                Integer.parseInt(config.getProperty(Config.WORKLOAD_KEY)),
                config.getProperty(Config.WORKLOAD_DISTRIBUTION), resolveSeed(config),
                "general".equals(type) ? null : type, config.getProperty(Config.WORKLOAD_SAMPLING));
    }

    public static long resolveSeed(Properties config) {
        String value = config.getProperty(Config.WORKLOAD_SEED);
        if (value != null) return Long.parseLong(value);
        long seed = ThreadLocalRandom.current().nextLong();
        config.setProperty(Config.WORKLOAD_SEED, Long.toString(seed));
        return seed;
    }

    public void applyTo(Properties config) {
        if (sampling == null) config.remove(Config.WORKLOAD_SAMPLING);
        else config.setProperty(Config.WORKLOAD_SAMPLING, sampling);
        config.setProperty(Config.WORKLOAD_TYPE, workload == null ? "general" : workload);
        config.setProperty(Config.WORKLOAD_SESSION, Integer.toString(sessions));
        config.setProperty(Config.WORKLOAD_TRANSACTION, Integer.toString(transactions));
        config.setProperty(Config.WORKLOAD_OPERATION, Integer.toString(operations));
        config.setProperty(Config.WORKLOAD_READ_PROPORTION, Double.toString(readRatio));
        config.setProperty(Config.WORKLOAD_KEY, Integer.toString(keys));
        config.setProperty(Config.WORKLOAD_DISTRIBUTION, distribution);
        config.setProperty(Config.WORKLOAD_SEED, Long.toString(seed));
    }

    String distributionParameters() {
        switch (distribution) {
            case "zipf": return "exponent=" + ZIPF_EXPONENT;
            case "hotspot": return "fraction=" + HOT_FRACTION + ",probability=" + (1 - HOT_FRACTION);
            default: return "";
        }
    }

    String instanceId(int historyIndex) {
        if (historyIndex < 1) throw new IllegalArgumentException("History index must be positive");
        String identity = template() + "/" + generator() + "/" + seed + "/" + sessions + "/" + transactions
                + "/" + operations + "/" + readRatio + "/" + keys + "/" + distribution + "/"
                + distributionParameters() + "/" + historyIndex;
        return HistoryFingerprint.sha256(identity.getBytes(StandardCharsets.UTF_8));
    }

    static long seedOf(String id) {
        return Long.parseUnsignedLong(id.substring(0, 16), 16);
    }
}
