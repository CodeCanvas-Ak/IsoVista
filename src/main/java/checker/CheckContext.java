package checker;

import java.nio.file.Path;
import java.util.Properties;

/**
 * Immutable context for one checker invocation. Config is defensively copied and never contains
 * unfiltered caller credentials (it is produced by {@code IsolatedCheckerConfig.forChecker}).
 */
public final class CheckContext {
    private final String selectionKey;
    private final IsolationLevel isolation;
    private final String format;
    private final Properties config;
    private final Path archive;
    private final Path historySource;
    private final String historySha256;

    public CheckContext(String selectionKey, IsolationLevel isolation, String format, Properties config,
                        Path archive, Path historySource, String historySha256) {
        this.selectionKey = selectionKey;
        this.isolation = isolation;
        this.format = format;
        Properties copy = new Properties();
        if (config != null) {
            copy.putAll(config);
        }
        this.config = copy;
        this.archive = archive;
        this.historySource = historySource;
        this.historySha256 = historySha256;
    }

    public String getSelectionKey() {
        return selectionKey;
    }

    public IsolationLevel getIsolation() {
        return isolation;
    }

    public String getFormat() {
        return format;
    }

    public Properties getConfig() {
        Properties copy = new Properties();
        copy.putAll(config);
        return copy;
    }

    public Path getArchive() {
        return archive;
    }

    public Path getHistorySource() {
        return historySource;
    }

    public String getHistorySha256() {
        return historySha256;
    }
}
