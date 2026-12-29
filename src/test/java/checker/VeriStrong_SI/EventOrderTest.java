package checker.VeriStrong_SI;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EventOrderTest {
    @Test
    void lateTailReaderInvalidatesOnlyTheCandidate() {
        var order = new EventOrder(5);
        order.before(0, 1);
        order.before(1, 4);
        order.before(2, 3);
        order.addKeySegments(List.of(new EventOrder.Segment(0, 1, 1, 4),
                new EventOrder.Segment(2, 3, 3, -1)));
        // The first schedule reads after commit 3. Moving event 4 before 3 works.
        assertEquals(Optional.empty(), order.checkCandidate());
        assertEquals(Optional.of(true), order.feasible());
    }

    @Test
    void failedBranchDoesNotConstrainItsSibling() {
        var order = new EventOrder(4);
        order.either(1, 0, 3, 2);
        // The first alternative forces both directions between 2 and 3.
        // Backtracking must discard those edges to find 0, 1, 3, 2.
        order.either(0, 1, 2, 3);
        order.either(0, 1, 3, 2);
        assertEquals(Optional.empty(), order.checkCandidate());
        assertEquals(Optional.of(true), order.feasible());
    }

    @Test
    void inconsistentAlternativesAreUnsatisfiable() {
        var order = new EventOrder(4);
        order.before(0, 1);
        order.before(1, 2);
        order.before(2, 3);
        order.either(2, 0, 3, 1);
        assertEquals(Optional.of(false), order.feasible());
    }

    @Test
    void incompleteSearchIsNotARejection() {
        var order = new EventOrder(4 * 65);
        for (int i = 0; i < 4 * 65; i += 4) order.either(i + 1, i, i + 3, i + 2);
        assertEquals(Optional.empty(), order.feasible());
    }
}
