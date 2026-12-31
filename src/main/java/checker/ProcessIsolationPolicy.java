package checker;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * Whether an invocation runs inside a short-lived worker JVM.
 * A checker running JNI in-process today uses {@link #ON_TIMEOUT} so a bounded call gets a hard kill boundary.
 */
public enum ProcessIsolationPolicy {
    NEVER("never"),
    ON_TIMEOUT("on_timeout"),
    ALWAYS("always");

    private final String value;

    ProcessIsolationPolicy(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static ProcessIsolationPolicy fromValue(String value) {
        if (value != null) {
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            for (ProcessIsolationPolicy candidate : values()) {
                if (candidate.value.equals(normalized)) {
                    return candidate;
                }
            }
        }
        throw new IllegalArgumentException("Unknown process isolation policy: " + value);
    }

    /**
     * Decide isolation for one call.
     *
     * @param timeoutMs             caller timeout budget; non-positive means no timeout budget
     * @param alreadyDedicatedJvm   true when the caller JVM is itself a dedicated one-check JVM
     */
    public boolean shouldIsolate(long timeoutMs, boolean alreadyDedicatedJvm) {
        if (alreadyDedicatedJvm) {
            return false;
        }
        return switch (this) {
            case NEVER -> false;
            case ON_TIMEOUT -> timeoutMs > 0L;
            case ALWAYS -> true;
        };
    }
}
