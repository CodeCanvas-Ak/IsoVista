package checker.PolySI;

import checker.Checker;
import checker.IsolationLevel;
import checker.PolySI.verifier.SERVerifier;
import config.Config;
import history.History;

import java.util.Map;
import java.util.Properties;

/** Serializability solver on committed register histories and doctor-duty projections. */
public final class PolySER<K, V> implements Checker<K, V> {
    public static final String NAME = "PolySER";
    private SERVerifier<?, ?> verifier;

    public PolySER(Properties properties) {
        if (!IsolationLevel.SERIALIZABLE.name().equals(properties.getProperty(Config.CHECKER_ISOLATION))) {
            throw new IllegalArgumentException("PolySER requires SERIALIZABLE");
        }
    }

    @Override
    public boolean verify(History<K, V> history) {
        return audit(history);
    }

    boolean audit(History<?, ?> history) {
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
