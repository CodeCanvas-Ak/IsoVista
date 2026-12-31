package checker;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Code-level module for one checker family: how to construct fresh instances and how each history
 * format is adapted. A module may back several selection keys (e.g. RC/RR/RA/TCC sharing one module) and
 * must match the format set declared by each manifest entry that references it.
 */
public final class CheckerModule {
    private final String name;
    private final Class<? extends Checker> checkerClass;
    private final CheckerFactory factory;
    private final Map<String, HistoryAdapter<?, ?>> formats;

    public CheckerModule(String name, Class<? extends Checker> checkerClass,
                         CheckerFactory factory, Map<String, HistoryAdapter<?, ?>> formats) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Module name must be non-blank");
        }
        this.checkerClass = Objects.requireNonNull(checkerClass, "checkerClass");
        this.factory = Objects.requireNonNull(factory, "factory");
        if (formats == null || formats.isEmpty()) {
            throw new IllegalArgumentException("Module " + name + " must declare at least one format adapter");
        }
        Map<String, HistoryAdapter<?, ?>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, HistoryAdapter<?, ?>> entry : formats.entrySet()) {
            String key = normalizeFormat(entry.getKey());
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("Null adapter for format " + key + " in module " + name);
            }
            if (copy.put(key, entry.getValue()) != null) {
                throw new IllegalArgumentException("Duplicate format adapter " + key + " in module " + name);
            }
        }
        this.name = name;
        this.formats = Collections.unmodifiableMap(copy);
    }

    public static String normalizeFormat(String format) {
        if (format == null || format.isBlank()) {
            throw new IllegalArgumentException("Format must be non-blank");
        }
        return format.trim().toLowerCase(Locale.ROOT);
    }

    public String getName() {
        return name;
    }

    public Class<? extends Checker> getCheckerClass() {
        return checkerClass;
    }

    public CheckerFactory getFactory() {
        return factory;
    }

    public Map<String, HistoryAdapter<?, ?>> getFormats() {
        return formats;
    }
}
