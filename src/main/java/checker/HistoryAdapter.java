package checker;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Stateless adapter binding one history format to one checker's type-specific entry point.
 * Adapters are shared singletons in the catalog; per-run state lives on the checker instance or {@link CheckContext}.
 *
 * @param <C> checker type
 * @param <H> input type (a register {@link history.History} subtype or a workload history type)
 */
public abstract class HistoryAdapter<C extends Checker, H> {
    private final Class<C> checkerType;
    private final Class<H> inputType;
    private final java.util.function.Function<java.nio.file.Path, Object> workerLoader;

    protected HistoryAdapter(Class<C> checkerType, Class<H> inputType) {
        this(checkerType, inputType, null);
    }

    protected HistoryAdapter(Class<C> checkerType, Class<H> inputType,
                             java.util.function.Function<java.nio.file.Path, Object> workerLoader) {
        this.checkerType = Objects.requireNonNull(checkerType, "checkerType");
        this.inputType = Objects.requireNonNull(inputType, "inputType");
        this.workerLoader = workerLoader;
    }

    /**
     * Optional input loader used by isolated worker JVMs for formats that are neither
     * built-in register histories nor registered PredicateType formats. Returns null by default.
     */
    public final java.util.function.Function<java.nio.file.Path, Object> getWorkerLoader() {
        return workerLoader;
    }

    /** Returns an immutable adapter copy carrying the supplied worker input loader. */
    public final HistoryAdapter<C, H> withWorkerLoader(
            java.util.function.Function<java.nio.file.Path, Object> loader) {
        Objects.requireNonNull(loader, "loader");
        HistoryAdapter<C, H> self = this;
        return new HistoryAdapter<>(checkerType, inputType, loader) {
            @Override
            public String limitation(C checker, H input, CheckContext context) {
                return self.limitation(checker, input, context);
            }

            @Override
            public boolean verify(C checker, H input, CheckContext context) {
                return self.verify(checker, input, context);
            }
        };
    }

    public final Class<C> getCheckerType() {
        return checkerType;
    }

    public final Class<H> getInputType() {
        return inputType;
    }

    /** Optional pre-verification limitation; non-null means skip before running the checker. */
    public String limitation(C checker, H input, CheckContext context) {
        return null;
    }

    public abstract boolean verify(C checker, H input, CheckContext context);

    @FunctionalInterface
    public interface Call<C extends Checker, H> {
        boolean verify(C checker, H input, CheckContext context);
    }

    public static <C extends Checker, H> HistoryAdapter<C, H> of(
            Class<H> inputType, Class<C> checkerType, Call<C, H> call) {
        Objects.requireNonNull(call, "call");
        return new HistoryAdapter<>(checkerType, inputType) {
            @Override
            public boolean verify(C checker, H input, CheckContext context) {
                return call.verify(checker, input, context);
            }
        };
    }

    public static <C extends Checker, H> HistoryAdapter<C, H> limited(
            Class<H> inputType, Class<C> checkerType, Function<H, String> limitation, Call<C, H> call) {
        Objects.requireNonNull(limitation, "limitation");
        return new HistoryAdapter<>(checkerType, inputType) {
            @Override
            public String limitation(C checker, H input, CheckContext context) {
                return limitation.apply(input);
            }

            @Override
            public boolean verify(C checker, H input, CheckContext context) {
                return call.verify(checker, input, context);
            }
        };
    }

    public static <C extends Checker, H> HistoryAdapter<C, H> limitedByChecker(
            Class<H> inputType, Class<C> checkerType, BiFunction<C, H, String> limitation, Call<C, H> call) {
        Objects.requireNonNull(limitation, "limitation");
        return new HistoryAdapter<>(checkerType, inputType) {
            @Override
            public String limitation(C checker, H input, CheckContext context) {
                return limitation.apply(checker, input);
            }

            @Override
            public boolean verify(C checker, H input, CheckContext context) {
                return call.verify(checker, input, context);
            }
        };
    }

    public final String limitFor(Checker<?, ?> checker, Object input, CheckContext context) {
        if (checker == null || !checkerType.isInstance(checker)) {
            throw new IllegalArgumentException("Expected checker " + checkerType.getSimpleName() + " but got "
                    + (checker == null ? "null" : checker.getClass().getName()));
        }
        return limitation(checkerType.cast(checker), inputType.cast(input), context);
    }

    public final boolean verifyWith(Checker<?, ?> checker, Object input, CheckContext context) {
        if (checker == null || !checkerType.isInstance(checker)) {
            throw new IllegalArgumentException("Expected checker " + checkerType.getSimpleName() + " but got "
                    + (checker == null ? "null" : checker.getClass().getName()));
        }
        return verify(checkerType.cast(checker), inputType.cast(input), context);
    }
}
