package util;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

public final class SessionTasks {
    private SessionTasks() {
    }

    public static void run(List<Callable<Void>> tasks) throws InterruptedException {
        if (tasks.isEmpty()) {
            return;
        }
        var executor = Executors.newFixedThreadPool(tasks.size());
        try {
            for (var result : executor.invokeAll(tasks)) {
                result.get();
            }
        } catch (ExecutionException e) {
            throw new IllegalStateException("Session execution failed", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            executor.shutdownNow();
        }
    }
}
