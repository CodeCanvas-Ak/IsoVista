import checker.PolySI.verifier.SIVerifier;
import history.History;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestSIVerifier extends VerifierCases {
    @Override
    boolean audit(History<String, Integer> history) {
        return new SIVerifier<>(history).audit();
    }

    @Test
    void serializability() {
        assertTrue(audit(writeSkew()));
    }

    @Test
    void example1() {
        assertTrue(audit(threeSessionCycle()));
    }
}
