package checker.PolySI;

import checker.Checker;
import checker.IsolationLevel;
import checker.PolySI.verifier.SIVerifier;
import config.Config;
import history.History;
import util.Profiler;

import java.util.Map;
import java.util.Properties;

public class PolySI<VarType, ValType> implements Checker<VarType, ValType> {
    private final Profiler profiler = Profiler.getInstance();

    private SIVerifier verifier;

    public static final String NAME = "PolySI";

    private final Properties config;

    public PolySI(Properties config) {
        this.config = config;
        var isolation = IsolationLevel.valueOf(config.getProperty(Config.CHECKER_ISOLATION));
        if (isolation != IsolationLevel.SNAPSHOT_ISOLATION) {
            throw new IllegalArgumentException("PolySI requires SNAPSHOT_ISOLATION");
        }
    }

    /** Constructor configuration of this instance (used to configure isolated worker instances). */
    public Properties getConfig() {
        return config;
    }

    @Override
    public boolean verify(History<VarType, ValType> history) {
        return audit(history);
    }

    boolean audit(History<?, ?> history) {
        verifier = null;

        boolean elleHistory = "elle".equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE));
        History<?, ?> input = elleHistory ? history.withElleInitialization() : history;

        profiler.startTick("ENTIRE_EXPERIMENT");
        verifier = new SIVerifier<>(input, elleHistory);
        try {
            return verifier.audit();
        } finally {
            profiler.endTick("ENTIRE_EXPERIMENT");
        }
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
