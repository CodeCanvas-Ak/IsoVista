package checker;

import java.util.List;

/**
 * Optional ServiceLoader extension point for pluggable checkers shipped on the classpath
 * (or in an external JAR) without touching Main, CheckerRunner or built-in modules.
 * Built-in checkers use the explicit list in BuiltinCheckerModules instead.
 */
public interface CheckerExtension {
    List<CheckerCatalog.Registration> registrations();
}
