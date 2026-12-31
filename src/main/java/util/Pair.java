package util;

import java.io.Serializable;
import java.util.Objects;

/**
 * Minimal immutable key-value pair with null support and no external toolkit dependency.
 * Null keys and values are allowed; equals/hashCode/toString match the historical contract.
 */
public final class Pair<A, B> implements Serializable {
    private static final long serialVersionUID = 1L;

    private final A key;
    private final B value;

    public Pair(A key, B value) {
        this.key = key;
        this.value = value;
    }

    public static <A, B> Pair<A, B> of(A key, B value) {
        return new Pair<>(key, value);
    }

    public A getKey() {
        return key;
    }

    public B getValue() {
        return value;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Pair<?, ?> pair)) {
            return false;
        }
        return Objects.equals(key, pair.key) && Objects.equals(value, pair.value);
    }

    @Override
    public int hashCode() {
        int result = 7;
        result = 31 * result + (key != null ? key.hashCode() : 0);
        result = 31 * result + (value != null ? value.hashCode() : 0);
        return result;
    }

    @Override
    public String toString() {
        return key + "=" + value;
    }
}
