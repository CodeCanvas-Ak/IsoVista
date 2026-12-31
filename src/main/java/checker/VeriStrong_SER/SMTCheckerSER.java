package checker.VeriStrong_SER;

import checker.NativeSMTChecker;
import history.History;
import checker.PolySI.verifier.AnomalyInterpreter;

import java.util.Properties;

public class SMTCheckerSER<K, V> extends NativeSMTChecker<K, V> {
    public static final String NAME = "SMT_SER";

    public SMTCheckerSER(Properties config) {
        super(config);
    }

    @Override
    protected boolean solve(String path, String historyType, String profilePath) {
        return LibSMTCheckerSER.INSTANCE.verify(path, "info", true, "acyclic-minisat", historyType, true, profilePath);
    }

    @Override
    protected String explain(History<K, V> input, boolean elle) {
        return AnomalyInterpreter.interpretSER(input);
    }
}
