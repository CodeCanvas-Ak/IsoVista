package checker.PolySI;

import checker.Checker;
import checker.IsolationLevel;
import checker.PolySI.verifier.SERVerifier;
import config.Config;
import history.History;
import history.Operation;
import org.apache.commons.lang3.tuple.Pair;

import java.util.HashSet;
import java.util.Map;
import java.util.Properties;

/** Adapter for the existing serializability solver on committed register histories. */
public final class PolySER<K, V> implements Checker<K, V> {
    public static final String NAME = "PolySER";
    private SERVerifier<K, V> verifier;

    public PolySER(Properties properties) {
        if (!IsolationLevel.SERIALIZABLE.name().equals(properties.getProperty(Config.CHECKER_ISOLATION))) {
            throw new IllegalArgumentException("PolySER requires SERIALIZABLE");
        }
    }

    @Override
    public boolean supportsHistoryType(String historyType) {
        return "text".equalsIgnoreCase(historyType);
    }

    @Override
    public boolean verify(History<K, V> history) {
        verifier = null;
        var writes = new HashSet<Pair<K, V>>();
        for (var operation : history.getOperations()) {
            if (operation.getType() == Operation.Type.WRITE
                    && !writes.add(Pair.of(operation.getKey(), operation.getValue()))) {
                throw new IllegalArgumentException("PolySER requires unique write values per key");
            }
        }
        verifier = new SERVerifier<>(history);
        return verifier.audit();
    }

    @Override
    public void outputDotFile(String path) {
        verifier.outputDotFile(path);
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return verifier == null || verifier.getStageTime() == null ? Map.of() : verifier.getStageTime();
    }
}
