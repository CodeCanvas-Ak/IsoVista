package checker;

import java.util.Objects;

/**
 * Resolved triple for one (selectionKey, format) pair: manifest entry, code module and format adapter.
 * Only combinations both declared in the manifest and adapted in the module produce a binding.
 */
public final class CheckerBinding {
    private final CheckerCatalog.Entry entry;
    private final String format;
    private final CheckerModule module;
    private final HistoryAdapter<?, ?> adapter;

    public CheckerBinding(CheckerCatalog.Entry entry, String format,
                          CheckerModule module, HistoryAdapter<?, ?> adapter) {
        this.entry = Objects.requireNonNull(entry, "entry");
        this.format = CheckerModule.normalizeFormat(format);
        this.module = Objects.requireNonNull(module, "module");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        if (adapter.getInputType() == null) {
            throw new IllegalArgumentException("Adapter for " + entry.getConfig() + "/" + this.format + " has no input type");
        }
    }

    public CheckerCatalog.Entry getEntry() {
        return entry;
    }

    public String getFormat() {
        return format;
    }

    public CheckerModule getModule() {
        return module;
    }

    public HistoryAdapter<?, ?> getAdapter() {
        return adapter;
    }
}
