package checker.result;

import lombok.Builder;
import lombok.Value;

import java.nio.file.Path;
import java.util.Properties;

/** Immutable request for a catalog-dispatched verification run. */
@Value
@Builder(toBuilder = true)
public class CheckRequest {
    /** Manifest selection key (checker.isolation value, e.g. SNAPSHOT_ISOLATION or an extension key). */
    String selectionKey;
    /** History format id (e.g. text, elle, ycsb-scan). Normalized to lowercase by the runner. */
    String format;
    /** Input object: a register History (or subtype) or a PredicateHistory instance. */
    Object input;
    /** Source configuration; filtered through IsolatedCheckerConfig.forChecker before reaching a checker. */
    Properties config;
    String historySha256;
    long timeoutMs;
    /** Original history source file when available (supplies verbatim elle EDN bytes to workers). */
    Path historySource;
    /** Archive directory for projection side files. */
    Path archive;
}
