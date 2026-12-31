package checker.result;

import checker.CheckerCatalog;
import checker.IsolationLevel;
import config.Config;
import config.ConfigSanitizer;

import java.util.Properties;

/**
 * Checker-scoped configuration model shared by in-process construction and isolated worker transport.
 *
 * <p>Only non-sensitive checker parameters and checker input paths belong in checker config. Database
 * connection settings ({@code db.*}), secret-bearing properties, and credential-bearing URLs stay in
 * the collector/runtime layer and never reach a checker or a worker temporary file. Every returned
 * {@link Properties} is a fresh private copy, so callers never share mutable config with a checker.</p>
 */
public final class IsolatedCheckerConfig {
    private static final String[] WORKER_PROTOCOL_KEYS = {
            "checker_class", "history_sha256"
    };

    private IsolatedCheckerConfig() {
    }

    /**
     * Build the effective checker properties for a resolved isolation and input format.
     * Keeps checker/custom keys (and {@code history.path} for checkers that read an input file),
     * drops collector/database and secret settings, and pins {@code checker.isolation} and
     * {@code history.type} to the already-resolved spec and format.
     */
    public static Properties forChecker(Properties source, IsolationLevel resolvedIsolation, String historyType) {
        if (resolvedIsolation == null) {
            throw new IllegalArgumentException("Missing resolved isolation: pass a non-null IsolationLevel");
        }
        if (historyType == null || historyType.isBlank()) {
            throw new IllegalArgumentException("Missing history format: history.type must be non-blank");
        }
        validateConsistency(source, resolvedIsolation, historyType);
        return pinFiltered(source, resolvedIsolation, historyType);
    }

    /** Secret/protocol filtering plus pinning without re-validating already-accepted caller values. */
    static Properties pinFiltered(Properties source, IsolationLevel resolvedIsolation, String historyType) {
        Properties out = new Properties();
        if (source != null) {
            copyAllowed(out, source);
        }
        if (resolvedIsolation != null) {
            out.setProperty(Config.CHECKER_ISOLATION, resolvedIsolation.name());
        }
        if (historyType != null && !historyType.isBlank()) {
            out.setProperty(Config.HISTORY_TYPE, historyType);
        }
        return out;
    }

    /**
     * Build the exact properties file content for an isolated worker.
     * Merges instance constructor config (when exposed) and per-run config into a private copy,
     * validates isolation and format consistency without guessing SI or SER, and pins
     * {@code history.path} to the worker-local input file.
     */
    static Properties forWorker(Properties runConfig, Properties instanceConfig,
                                IsolationLevel resolvedIsolation, String historyType,
                                String workerInputPath) {
        Properties merged = new Properties();
        if (instanceConfig != null) {
            merged.putAll(instanceConfig);
        }
        if (runConfig != null) {
            merged.putAll(runConfig);
        }

        IsolationLevel fromConfig = parseConfiguredIsolation(merged.getProperty(Config.CHECKER_ISOLATION));
        IsolationLevel resolved;
        if (resolvedIsolation != null) {
            if (fromConfig != null && fromConfig != resolvedIsolation) {
                throw new IllegalArgumentException("Conflicting checker.isolation " + fromConfig
                        + " and resolved isolation " + resolvedIsolation.name());
            }
            resolved = resolvedIsolation;
        } else if (fromConfig != null) {
            resolved = fromConfig;
        } else {
            throw new IllegalArgumentException("Missing checker.isolation: pass a resolved IsolationLevel or "
                    + "a non-blank single checker.isolation property; refusing to guess SNAPSHOT_ISOLATION or SERIALIZABLE");
        }

        if (historyType == null || historyType.isBlank()) {
            throw new IllegalArgumentException("Missing history format: historyType must be non-blank");
        }
        String configuredType = merged.getProperty(Config.HISTORY_TYPE);
        if (configuredType != null && !configuredType.isBlank()
                && !configuredType.trim().equalsIgnoreCase(historyType.trim())) {
            throw new IllegalArgumentException("Conflicting history.type " + configuredType
                    + " and isolated input format " + historyType);
        }

        Properties out = forChecker(merged, resolved, historyType.trim());
        out.setProperty(Config.HISTORY_PATH, workerInputPath);
        return out;
    }

    /** Constructor properties exposed through a public getConfig() convention, copied privately. */
    static Properties instanceProperties(checker.Checker<?, ?> checker) {
        Properties source = null;
        if (checker != null) {
            try {
                var method = checker.getClass().getMethod("getConfig");
                if (Properties.class.isAssignableFrom(method.getReturnType()) && method.getParameterCount() == 0) {
                    Object value = method.invoke(checker);
                    if (value instanceof Properties) {
                        source = (Properties) value;
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // No public Properties getConfig() convention: callers pass explicit config Properties.
            }
        }
        Properties copy = new Properties();
        if (source != null) {
            copy.putAll(source);
        }
        return copy;
    }

    private static IsolationLevel parseConfiguredIsolation(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return IsolationLevel.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid checker.isolation '" + value
                    + "': expected a single resolved IsolationLevel name (not a selection key or list)", e);
        }
    }

    private static void validateConsistency(Properties source, IsolationLevel resolvedIsolation,
                                            String historyType) {
        if (source == null) {
            return;
        }
        String configuredType = source.getProperty(Config.HISTORY_TYPE);
        if (configuredType != null && !configuredType.isBlank()
                && !configuredType.trim().equalsIgnoreCase(historyType.trim())) {
            throw new IllegalArgumentException("Conflicting history.type " + configuredType
                    + " and input format " + historyType);
        }
        String rawIsolation = source.getProperty(Config.CHECKER_ISOLATION);
        if (rawIsolation == null || rawIsolation.isBlank()) {
            return;
        }
        String value = rawIsolation.trim();
        if (value.indexOf('[') >= 0 || value.indexOf(']') >= 0 || value.indexOf(',') >= 0) {
            // Multi-selection specification: each selected entry pins its own resolved level.
            return;
        }
        IsolationLevel declared = null;
        try {
            declared = IsolationLevel.valueOf(value);
        } catch (IllegalArgumentException ignored) {
            CheckerCatalog.Entry entry = CheckerCatalog.find(value);
            if (entry != null) {
                declared = entry.getIsolation();
            }
        }
        if (declared != null && declared != resolvedIsolation) {
            throw new IllegalArgumentException("Conflicting checker.isolation " + value
                    + " and resolved isolation " + resolvedIsolation.name());
        }
    }

    private static void copyAllowed(Properties target, Properties source) {
        for (String name : source.stringPropertyNames()) {
            if (!isAllowedProperty(name, source.getProperty(name))) {
                continue;
            }
            target.setProperty(name, source.getProperty(name));
        }
    }

    private static boolean isAllowedProperty(String key, String value) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("db.") || value == null) {
            return false;
        }
        for (String protocolKey : WORKER_PROTOCOL_KEYS) {
            if (protocolKey.equals(lower)) {
                return false;
            }
        }
        if (ConfigSanitizer.isSecretKey(key)) {
            return false;
        }
        String trimmedValue = value.trim();
        if (trimmedValue.startsWith("jdbc:") || ConfigSanitizer.hasUrlCredentials(value)) {
            return false;
        }
        return true;
    }
}
