package checker.PolySI.verifier;

import checker.PolySI.graph.KnownGraph;
import history.History;
import util.AnomalyInterpreter;

import java.util.Collection;

public class SIVerifier<K, V> extends PolyVerifier<K, V> {
    public SIVerifier(History<K, V> history) {
        this(history, false);
    }

    public SIVerifier(History<K, V> history, boolean elleHistory) {
        super(history, elleHistory, "SI_VERIFY_INT");
    }

    @Override
    PolySolver<K, V> encode(KnownGraph<K, V> graph, Collection<SIConstraint<K, V>> constraints) {
        return new SISolver<>(history, graph, constraints);
    }

    @Override
    String explainWithoutPruning() {
        return AnomalyInterpreter.interpretSIFallback(history, elleHistory);
    }
}
