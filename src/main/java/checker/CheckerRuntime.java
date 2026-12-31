package checker;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * How a checker's core engine runs: in the JVM, through JNI in-process libraries, or as an external tool.
 * Orthogonal to {@link ProcessIsolationPolicy}, which decides process-level lifecycle per invocation.
 */
public enum CheckerRuntime {
    JVM("jvm"),
    NATIVE("native"),
    EXTERNAL("external");

    private final String value;

    CheckerRuntime(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static CheckerRuntime fromValue(String value) {
        if (value != null) {
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (CheckerRuntime candidate : values()) {
                if (candidate.value.equals(normalized)) {
                    return candidate;
                }
            }
        }
        throw new IllegalArgumentException("Unknown checker runtime: " + value);
    }
}
