package checker;

import java.util.Properties;

/**
 * Explicit factory creating a fresh, isolated checker instance per verification call.
 * Checker instances hold per-run mutable state (solver handles, bug graphs) and must never be shared across runs.
 */
@FunctionalInterface
public interface CheckerFactory {
    Checker<?, ?> create(Properties config);
}
