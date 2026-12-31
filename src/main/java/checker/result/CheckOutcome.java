package checker.result;

import checker.Checker;

import java.nio.file.Path;

/**
 * Lifecycle handle for one CheckerRunner.runSelected call. Holds the exact checker instance
 * (for in-process counterexample output) or the retained worker handle (for isolated REJECT
 * counterexample copy) so no global weak-reference table is needed. Close after use.
 */
public final class CheckOutcome implements AutoCloseable {
    private final CheckerResult result;
    private final Checker<?, ?> checker;
    private IsolatedCheckerRunner.IsolatedRun isolated;
    private boolean closed;

    CheckOutcome(CheckerResult result, Checker<?, ?> checker, IsolatedCheckerRunner.IsolatedRun isolated) {
        this.result = result;
        this.checker = checker;
        this.isolated = isolated;
    }

    public CheckerResult getResult() {
        return result;
    }

    /**
     * Archive this run's counterexample into bugDirectory. Non-REJECT runs never produce a
     * counterexample and always return null. Closes retained worker resources when done.
     */
    public synchronized String archiveCounterexample(Path bugDirectory) {
        if (closed) {
            return null;
        }
        try {
            if (result == null || result.getStatus() != CheckerStatus.REJECT) {
                return null;
            }
            if (isolated != null) {
                return isolated.copyCounterexampleTo(bugDirectory);
            }
            if (checker == null || bugDirectory == null) {
                return null;
            }
            try {
                java.nio.file.Files.createDirectories(bugDirectory);
            } catch (java.io.IOException e) {
                result.setCounterexampleNote("cannot create bug directory: " + e);
                return null;
            }
            return CheckerRunner.archiveCounterexample(result, checker, bugDirectory);
        } finally {
            close();
        }
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            if (isolated != null) {
                isolated.close();
                isolated = null;
            }
        }
    }
}
