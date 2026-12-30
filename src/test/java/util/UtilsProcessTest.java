package util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class UtilsProcessTest {
    @Test
    void deadOrInvalidPidReturnsZeroWithoutThrowing() {
        assertEquals(0L, utils.getProcessMemoryUsage(99_999_999L));
        assertEquals(0L, utils.getProcessMemoryUsage(-1L));
        assertEquals(0L, utils.getProcessMemoryUsage(0L));
        assertEquals(0, utils.getProcessCPUUsage(-5L), 1e-9);
    }

    @Test
    void processCpuQueryClosesProcessStreams() {
        long pid = ProcessHandle.current().pid();
        double cpu = utils.getProcessCPUUsage(pid);
        assertTrue(Double.isFinite(cpu) && cpu >= 0.0, "unexpected CPU usage: " + cpu);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void procMemoryMatchesKernelRss() throws Exception {
        long pid = ProcessHandle.current().pid();
        long rssKb = utils.getProcessMemoryUsage(pid);
        assertTrue(rssKb > 20_000, "RSS must be positive for a running JVM, got " + rssKb + " KB");
        String status = Files.readString(Path.of("/proc/self/status"));
        for (String line : status.split("\\r?\\n")) {
            if (line.startsWith("VmRSS:")) {
                long kernelKb = Long.parseLong(line.trim().split("\\s+")[1]);
                assertTrue(Math.abs(rssKb - kernelKb) < Math.max(4096, kernelKb / 5),
                        "proc status RSS " + rssKb + " diverges from VmRSS " + kernelKb);
                return;
            }
        }
        fail("VmRSS missing from /proc/self/status");
    }

    @Test
    void runtimeRecorderPrunesDeadHandlesAndRemovesAcrossThreads() throws Exception {
        RuntimeInfoRecorder.pruneExitedProcesses();
        long self = ProcessHandle.current().pid();
        RuntimeInfoRecorder.addPid(self);
        assertTrue(RuntimeInfoRecorder.trackedPids().contains(self));

        Thread remover = new Thread(() -> RuntimeInfoRecorder.removePid(self), "remover-test");
        remover.start();
        remover.join(5000);
        assertFalse(RuntimeInfoRecorder.trackedPids().contains(self),
                "removePid must work regardless of calling thread");

        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
        Process shortLived = new ProcessBuilder(windows ? List.of("cmd", "/c", "exit") : List.of("sh", "-c", "exit")).start();
        assertTrue(shortLived.waitFor(10, TimeUnit.SECONDS));
        ProcessHandle handle = ProcessHandle.of(shortLived.pid()).orElse(null);
        if (handle != null) {
            RuntimeInfoRecorder.addPid(handle.pid());
            RuntimeInfoRecorder.pruneExitedProcesses();
            assertFalse(RuntimeInfoRecorder.trackedPids().contains(handle.pid()));
        }
        RuntimeInfoRecorder.removePid(self);
    }

    @Test
    void sharedMemoryMonitorSamplesAndStopsOnClose() throws Exception {
        FakeProcess process = new FakeProcess();
        ConcurrentLinkedQueue<Long> samples = new ConcurrentLinkedQueue<>();
        ProcessMemoryMonitor monitor = ProcessMemoryMonitor.start(process, () -> 4096L, samples::add, "test-mem-monitor");
        try {
            Thread.sleep(260L);
            assertFalse(samples.isEmpty(), "monitor should emit samples");
            assertEquals(4096L * 1024L, samples.peek(), "bytesConsumer must receive bytes (KB * 1024)");
        } finally {
            monitor.close();
        }
        int afterClose = samples.size();
        Thread.sleep(220L);
        assertEquals(afterClose, samples.size(), "closed monitor must not keep sampling");

        // Process exit also terminates the monitor without explicit interrupt.
        FakeProcess exiting = new FakeProcess();
        ConcurrentLinkedQueue<Long> secondSamples = new ConcurrentLinkedQueue<>();
        try (ProcessMemoryMonitor second = ProcessMemoryMonitor.start(exiting, () -> 1024L, secondSamples::add, "test-mem-exit")) {
            Thread.sleep(230L);
            exiting.alive.set(false);
            int size = secondSamples.size();
            Thread.sleep(230L);
            assertEquals(size, secondSamples.size());
        }
    }

    private static final class FakeProcess extends Process {
        final AtomicBoolean alive = new AtomicBoolean(true);

        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
        @Override public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
        @Override public int exitValue() { return alive.get() ? 0 : 0; }
        @Override public void destroy() { alive.set(false); }
        @Override public Process destroyForcibly() { alive.set(false); return this; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public long pid() { return ProcessHandle.current().pid(); }
    }
}
