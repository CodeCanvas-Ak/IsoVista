package checker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/** One configuration can select one implementation and one resolved isolation level. */
public final class CheckerCatalog {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, Entry> CONFIGS = load();

    private CheckerCatalog() {}

    @Value
    public static class Entry {
        String config;
        String checker;
        IsolationLevel isolation;
        String label;
        List<String> formats;
        List<String> counterexamples;
        boolean registerComparison;

        @ConstructorProperties({"config", "checker", "isolation", "label", "formats", "counterexamples", "registerComparison"})
        public Entry(String config, String checker, IsolationLevel isolation, String label,
                     List<String> formats, List<String> counterexamples, boolean registerComparison) {
            this.config = config;
            this.checker = checker;
            this.isolation = isolation;
            this.label = label;
            this.formats = List.copyOf(formats);
            this.counterexamples = List.copyOf(counterexamples);
            this.registerComparison = registerComparison;
        }
    }

    private static Map<String, Entry> load() {
        try (var input = CheckerCatalog.class.getResourceAsStream("/isovista-checkers.json")) {
            if (input == null) throw new IllegalStateException("Missing isovista-checkers.json");
            return parse(input);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load isovista-checkers.json", e);
        }
    }

    static Map<String, Entry> parse(InputStream input) throws IOException {
        Map<String, Entry> entries = new LinkedHashMap<>();
        Set<String> experimentNames = new HashSet<>();
        for (Entry entry : JSON.readValue(input, Entry[].class)) {
            if (entry.config.isBlank() || entry.checker.isBlank() || entry.label.isBlank()
                    || entry.formats.isEmpty() || !Set.of("text", "elle", "range", "stock-level", "ycsb-scan", "smallbank-balance", "rubis-bid", "twitter-timeline", "doctor-duty").containsAll(entry.formats)
                    || entry.counterexamples.isEmpty()
                    || !Set.of("dot", "svg", "none").containsAll(entry.counterexamples)) {
                throw new IllegalArgumentException("Invalid checker declaration: " + entry.config);
            }
            if (entries.putIfAbsent(entry.config, entry) != null) {
                throw new IllegalArgumentException("Duplicate isolation config: " + entry.config);
            }
            if (entry.registerComparison && (!Set.of(IsolationLevel.SNAPSHOT_ISOLATION, IsolationLevel.SERIALIZABLE).contains(entry.isolation)
                    || !entry.formats.contains("text") || entry.counterexamples.size() != 1
                    || !experimentNames.add(entry.checker.toLowerCase(Locale.ROOT)))) {
                throw new IllegalArgumentException("Invalid register comparison entry: " + entry.config);
            }
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("Empty checker catalog");
        return Collections.unmodifiableMap(entries);
    }

    public static Entry require(String config) {
        Entry entry = CONFIGS.get(config);
        if (entry == null) throw new IllegalArgumentException("Unknown isolation config: " + config);
        return entry;
    }

    public static String label(String config) {
        Entry entry = CONFIGS.get(config);
        return entry == null ? config : entry.label;
    }

    public static String toJson() throws IOException {
        return JSON.writeValueAsString(CONFIGS.values());
    }

    // Explicit types load only class literals (no class initialization or classpath scanning).
    static final List<Class<? extends Checker>> IMPLEMENTATION_TYPES = List.of(
            checker.C4.C4.class,
            checker.C4.C4List.class,
            checker.PolySI.PolySI.class,
            checker.PolySI.PolySER.class,
            checker.VeriStrong_SI.SMTCheckerSI.class,
            checker.VeriStrong_SER.SMTCheckerSER.class,
            checker.Viper.Viper.class,
            checker.elle.Elle.class,
            checker.ScanSnapshot.class,
            checker.BalanceSnapshot.class,
            checker.RangeSnapshot.class,
            checker.TimelineSnapshot.class,
            checker.AuctionSnapshot.class,
            checker.StockSnapshot.class
    );

    private static final class Implementations {
        static final Map<String, Class<? extends Checker>> ALL = index(IMPLEMENTATION_TYPES);
    }

    static Map<String, Class<? extends Checker>> implementations() {
        return Implementations.ALL;
    }

    static Map<String, Class<? extends Checker>> index(Collection<Class<? extends Checker>> types) {
        Map<String, Class<? extends Checker>> classes = new HashMap<>();
        for (Class<? extends Checker> type : types) {
            if (!Modifier.isPublic(type.getModifiers()) || Modifier.isAbstract(type.getModifiers())) continue;
            try {
                String name = (String) type.getDeclaredField("NAME").get(null);
                type.getConstructor(Properties.class);
                var previous = classes.putIfAbsent(name.toLowerCase(Locale.ROOT), type);
                if (previous != null) {
                    throw new IllegalArgumentException("Duplicate checker " + name + " in "
                            + previous.getName() + " and " + type.getName());
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalArgumentException("Invalid checker class " + type.getName(), e);
            }
        }
        for (Entry entry : CONFIGS.values()) {
            if (!classes.containsKey(entry.checker.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Missing checker " + entry.checker + " for " + entry.config);
            }
        }
        return Map.copyOf(classes);
    }

    public static Class<? extends Checker> implementation(String config) {
        return Implementations.ALL.get(require(config).checker.toLowerCase(Locale.ROOT));
    }
}
