package checker.PolySI.verifier;

import monosat.Lit;
import monosat.Solver;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("native")
class AssumptionOrderTest {
    @Test
    void ordersBothGroupsByLiteralNumberWithoutChangingMembership() throws Exception {
        try (var solver = new Solver()) {
            var a = new Lit(solver);
            var b = new Lit(solver);
            var c = new Lit(solver);
            var d = new Lit(solver);

            assertEquals(List.of(a, b, c, d), Utils.orderedAssumptions(List.of(d, b), List.of(c, a)));
            assertEquals(List.of(a, b, c, d), Utils.orderedAssumptions(List.of(b, d), List.of(a, c)));
        }
    }
}
