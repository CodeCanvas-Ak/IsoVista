package checker.VeriStrong_SI;

import checker.NativeSMTChecker;
import history.History;
import util.AnomalyInterpreter;

import java.util.Properties;

public class SMTCheckerSI<K, V> extends NativeSMTChecker<K, V> {
    public static final String NAME = "SMT_SI";

    public SMTCheckerSI(Properties config) {
        super(config);
    }

    @Override
    protected boolean solve(String path, String historyType, String profilePath) {
        return LibSMTCheckerSI.INSTANCE.verify(path, "info", true, "acyclic-minisat", historyType, true, profilePath);
    }

    @Override
    protected String explain(History<K, V> input, boolean elle) {
        return AnomalyInterpreter.interpretSI(input, elle);
    }
}
