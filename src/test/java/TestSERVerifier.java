import checker.PolySI.verifier.SERVerifier;
import history.History;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestSERVerifier extends VerifierCases {
    @TempDir
    Path tempDir;

    @Override
    boolean audit(History<String, Integer> history) {
        return new SERVerifier<>(history).audit();
    }

    private void assertConflict(History<String, Integer> history, String filename) throws IOException {
        var verifier = new SERVerifier<>(history);
        assertFalse(verifier.audit());
        Path dotPath = tempDir.resolve(filename);
        verifier.outputDotFile(dotPath.toString());
        assertFalse(Files.readString(dotPath).isBlank());
    }

    @Test
    void serializability() throws IOException {
        assertConflict(writeSkew(), "serializability.dot");
    }

    @Test
    void example1() throws IOException {
        assertConflict(threeSessionCycle(), "example.dot");
    }

    @Test
    void serializableHistory() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1));
        txn(h, 1, 1, read("x", 1));
        assertTrue(audit(h));
    }
}
