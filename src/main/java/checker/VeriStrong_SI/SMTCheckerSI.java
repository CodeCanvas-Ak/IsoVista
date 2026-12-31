package checker.VeriStrong_SI;

import checker.NativeSMTChecker;
import history.History;
import checker.PolySI.verifier.AnomalyInterpreter;

import java.util.Properties;

public class SMTCheckerSI<K, V> extends NativeSMTChecker<K, V> {
    public static final String NAME = "SMT_SI";

    public SMTCheckerSI(Properties config) {
        super(config);
    }

    @Override
    protected boolean violatesRegisterIsolation(History<K, V> input) {
        if (RegisterWriteConflict.exists(input)) {
            System.err.println("SMT_SI: mutually stale readers share a write key");
            return true;
        }
        return false;
    }

    @Override
    protected boolean confirmRegisterAcceptance(History<K, V> input) {
        if (!SnapshotOrder.hasInfeasibleGroup(input)) return true;
        System.err.println("SMT_SI: no consistent order of register snapshots and commits");
        return false;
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
