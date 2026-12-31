package generator;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import generator.general.TransactionPlan;
import generator.rubis.AuctionPlan;
import generator.twitter.TimelinePlan;
import generator.literature.DutyPlan;
import generator.smallbank.BalancePlan;
import generator.smallbank.SmallBankPlan;
import generator.tpcc.StockLevelPlan;
import generator.ycsb.ScanPlan;
import history.History;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Properties;

/** An immutable input shared by offline inspection, archiving and JDBC replay. */
public interface ExecutionPlan {
    String SUMMARY_FORMAT =
            "plan_sha256=%s sessions=%d pending_transactions=%d operations=%s attempts=%s retries=%s";

    interface Registers extends ExecutionPlan {
        History<Long, Long> newHistory();
    }

    /**
     * Offline summary of planned counts. Values that depend on runtime JDBC conflicts and retries
     * are reported as {@code unknown} rather than invented constants. Register replay retries aborted
     * transactions up to maxRestartTimes, so its attempts and retries are unknown.
     */
    default String summary() throws IOException {
        var pending = ((Registers) this).newHistory();
        return String.format(Locale.ROOT, SUMMARY_FORMAT, HistoryFingerprint.sha256(bytes()),
                pending.getSessions().size(), pending.getTransactions().size(),
                Integer.toString(pending.getOperations().size()), "unknown", "unknown");
    }

    void applyTo(Properties config);
    String instanceId();
    int historyIndex();
    Long seed();
    byte[] bytes() throws IOException;

    default String save(Path path) throws IOException {
        byte[] bytes = bytes();
        Files.write(path, bytes, StandardOpenOption.CREATE_NEW);
        return HistoryFingerprint.sha256(bytes);
    }

    static ExecutionPlan load(Path path, String expectedHash) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        if (expectedHash != null && !HistoryFingerprint.sha256(bytes).equalsIgnoreCase(expectedHash)) {
            throw new IOException("Plan SHA-256 mismatch: " + path);
        }
        // Inspect only the template. Large register plans should never require a second JSON tree.
        try (var parser = new JsonFactory().createParser(bytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IOException("Expected a plan object");
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                parser.nextToken();
                if ("template".equals(name)) {
                    if (StockLevelPlan.TEMPLATE.equals(parser.getValueAsString())) return StockLevelPlan.parse(bytes);
                    if (DutyPlan.TEMPLATE.equals(parser.getValueAsString())) return DutyPlan.parse(bytes);
                    if (TimelinePlan.TEMPLATE.equals(parser.getValueAsString())) return TimelinePlan.parse(bytes);
                    if (AuctionPlan.TEMPLATE.equals(parser.getValueAsString())) return AuctionPlan.parse(bytes);
                    if (BalancePlan.TEMPLATE.equals(parser.getValueAsString())) return BalancePlan.parse(bytes);
                    if (ScanPlan.supports(parser.getValueAsString())) return ScanPlan.parse(bytes);
                    if (RangePlan.TEMPLATE.equals(parser.getValueAsString())) return RangePlan.parse(bytes);
                    if (SmallBankPlan.TEMPLATE.equals(parser.getValueAsString())) return SmallBankPlan.parse(bytes);
                    break;
                }
                parser.skipChildren();
            }
        }
        return TransactionPlan.parse(bytes);
    }
}
