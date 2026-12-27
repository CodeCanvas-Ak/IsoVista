package util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.concurrent.FutureTask;
import static org.junit.jupiter.api.Assertions.*;

class ProfilerMemoryTest {
    private final Profiler profiler = Profiler.getInstance();
    // Above any real heap sample, without allocating memory.
    private static final long SAMPLE = Long.MAX_VALUE - 1;

    @AfterEach void clear() {
        profiler.clear();
    }

    @Test void concurrentCheckCannotConsumeOrResetAnotherPeak() throws Exception {
        profiler.startTick("check");
        Profiler.updateMemory(SAMPLE);
        var other = new FutureTask<Long>(() -> {
            var local = Profiler.getInstance();
            local.startTick("check");
            Profiler.updateMemory(SAMPLE - 1);
            local.endTick("check");
            return local.getMemory("check");
        });
        new Thread(other).start();
        long second = other.get();
        profiler.endTick("check");
        assertAll(() -> assertEquals(SAMPLE - 1, second),
                  () -> assertEquals(SAMPLE, profiler.getMemory("check")));
    }

    @Test void nestedStageHasItsOwnPeakAndPreservesParent() {
        profiler.startTick("check");
        Profiler.updateMemory(SAMPLE);
        profiler.startTick("phase");
        Profiler.updateMemory(SAMPLE - 1);
        profiler.endTick("phase");
        profiler.endTick("check");
        assertAll(() -> assertEquals(SAMPLE - 1, profiler.getMemory("phase")),
                  () -> assertEquals(SAMPLE, profiler.getMemory("check")));
    }

    @Test void completedWindowIgnoresLateSamplesEvenWhenTagIsReused() {
        profiler.startTick("check");
        var stale = profiler.memorySampler();
        stale.accept(SAMPLE - 1);
        profiler.endTick("check");
        profiler.startTick("check");
        stale.accept(SAMPLE);
        profiler.endTick("check");
        assertEquals(SAMPLE - 1, profiler.getMemory("check"));
        profiler.removeTag("check");
        profiler.startTick("check");
        stale.accept(SAMPLE);
        profiler.endTick("check");
        assertTrue(profiler.getMemory("check") < SAMPLE - 1);
    }

    @Test void nestedSampleContributesToBothWindows() {
        profiler.startTick("run");
        profiler.startTick("check");
        Profiler.updateMemory(SAMPLE);
        profiler.endTick("check");
        profiler.endTick("run");
        assertEquals(SAMPLE, profiler.getMemory("run"));
        assertEquals(SAMPLE, profiler.getMemory("check"));
    }
}
