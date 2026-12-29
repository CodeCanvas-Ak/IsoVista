package checker.PolySI.verifier;

import checker.PolySI.graph.KnownGraph;
import history.History;
import util.AnomalyInterpreter;

import java.util.Collection;

public class SERVerifier<K, V> extends PolyVerifier<K, V> {
    public SERVerifier(History<K, V> history) {
        super(history, false, "SER_VERIFY_INT");
    }

    @Override
    PolySolver<K, V> encode(KnownGraph<K, V> graph, Collection<SIConstraint<K, V>> constraints) {
        return new SERSolver<>(history, graph, constraints);
    }

    @Override
    String explainWithoutPruning() {
        return AnomalyInterpreter.interpretSERFallback(history);
    }
}
