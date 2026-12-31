package checker.result;

import checker.NativeSMTChecker;
import workload.PredicateType;

/**
 * Model and input-import assumptions attached to results. Each entry is
 * {@code "<machine-readable-short-code>: <human explanation>"}.
 */
public final class ModelAssumptions {

    public static final String TEXT_SESSION_ID_RENUMBERED =
            "text_session_id_renumbered: text import maps source session ids to sequential 0..n-1 ids "
                    + "in first-appearance order (transaction ids preserved)";

    public static final String ELLE_NONTERMINAL_EVENTS_DROPPED =
            "elle_nonterminal_events_dropped: elle import keeps only :ok and :fail records, drops in-flight "
                    + ":invoke and other non-terminal events (such as :info), ignores :time and :index metadata, "
                    + "records :fail writes as aborted writes, and assigns dense sequential transaction ids per session";

    public static final String NATIVE_TEXT_TXN_ID_RENUMBERED =
            "native_text_txn_id_renumbered: native SMT text input serialization renumbers non-empty transactions "
                    + "to dense 0-based indices in ascending original transaction order, so solver transaction ids "
                    + "can differ from original transaction ids";

    private ModelAssumptions() {
    }

    public static void addTo(CheckerResult result, String format, Class<?> checkerClass) {
        if (result == null || format == null) {
            return;
        }
        String normalized = format.trim().toLowerCase(java.util.Locale.ROOT);
        String predicateAssumption = PredicateType.assumptionOf(normalized);
        if (predicateAssumption != null) {
            addOnce(result, predicateAssumption);
            return;
        }
        if ("text".equals(normalized)) {
            addOnce(result, TEXT_SESSION_ID_RENUMBERED);
            if (checkerClass != null && NativeSMTChecker.class.isAssignableFrom(checkerClass)) {
                addOnce(result, NATIVE_TEXT_TXN_ID_RENUMBERED);
            }
        } else if ("elle".equals(normalized)) {
            addOnce(result, ELLE_NONTERMINAL_EVENTS_DROPPED);
        }
    }

    private static void addOnce(CheckerResult result, String assumption) {
        if (!result.getAssumptions().contains(assumption)) {
            result.getAssumptions().add(assumption);
        }
    }
}
