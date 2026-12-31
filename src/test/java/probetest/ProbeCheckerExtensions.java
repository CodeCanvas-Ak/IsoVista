package probetest;

import checker.CheckerCatalog;
import checker.CheckerExtension;
import checker.CheckerModule;
import checker.CheckerRuntime;
import checker.HistoryAdapter;
import checker.IsolationLevel;
import checker.ProcessIsolationPolicy;
import history.DutyHistory;
import history.History;

import java.util.List;
import java.util.Map;

/**
 * Explicit test extension registering probe modules and their test selection keys through
 * CheckerCatalog's standard extension point, so isolated worker JVMs resolve the same modules.
 */
public class ProbeCheckerExtensions implements CheckerExtension {
    @Override
    public List<CheckerCatalog.Registration> registrations() {
        var polyProbeModule = new CheckerModule(PolySIProbeChecker.NAME, PolySIProbeChecker.class,
                PolySIProbeChecker::new, Map.of(
                        "text", HistoryAdapter.<PolySIProbeChecker, History>of(History.class, PolySIProbeChecker.class,
                                (c, h, ctx) -> c.verify(h)),
                        "elle", HistoryAdapter.<PolySIProbeChecker, History>of(History.class, PolySIProbeChecker.class,
                                (c, h, ctx) -> c.verify(h)),
                        "doctor-duty", HistoryAdapter.of(DutyHistory.class, PolySIProbeChecker.class,
                                (c, h, ctx) -> c.verifyDuty(h, ctx.getArchive()))));
        var polyProbeEntry = new CheckerCatalog.Entry("POLYSI_PROBE_TEST", PolySIProbeChecker.NAME,
                IsolationLevel.SNAPSHOT_ISOLATION, "PolySIProbe", CheckerRuntime.NATIVE,
                ProcessIsolationPolicy.ON_TIMEOUT, List.of("text", "elle", "doctor-duty"), List.of("dot"), false);

        var configProbeModule = new CheckerModule(ConfigProbeChecker.NAME, ConfigProbeChecker.class,
                ConfigProbeChecker::new, Map.of(
                        "text", HistoryAdapter.<ConfigProbeChecker, History>of(History.class, ConfigProbeChecker.class,
                                (c, h, ctx) -> c.verify(h)),
                        "doctor-duty", HistoryAdapter.of(DutyHistory.class, ConfigProbeChecker.class,
                                (c, h, ctx) -> c.verifyDuty(h, ctx.getArchive()))));
        var configProbeEntry = new CheckerCatalog.Entry("CONFIG_PROBE_TEST", ConfigProbeChecker.NAME,
                IsolationLevel.SNAPSHOT_ISOLATION, "ConfigProbe", CheckerRuntime.JVM,
                ProcessIsolationPolicy.NEVER, List.of("text", "doctor-duty"), List.of("dot"), false);

        return List.of(new CheckerCatalog.Registration(polyProbeEntry, polyProbeModule),
                new CheckerCatalog.Registration(configProbeEntry, configProbeModule),
                customPayloadRegistration(),
                sanitizeProbeRegistration());
    }

    public static class SanitizeProbeChecker implements checker.Checker<Object, Object> {
        public static final String NAME = "SanitizeProbe";
        private final java.util.Properties config;

        public SanitizeProbeChecker(java.util.Properties config) {
            this.config = config;
        }

        boolean runCheck() {
            String target = config.getProperty("probe.capture_path");
            if (target == null) throw new IllegalStateException("missing probe.capture_path");
            java.util.Properties out = new java.util.Properties();
            out.putAll(config);
            out.setProperty("captured_pid", Long.toString(ProcessHandle.current().pid()));
            try (var writer = java.nio.file.Files.newOutputStream(java.nio.file.Path.of(target))) {
                out.store(writer, "captured checker config");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return true;
        }

        @Override
        public boolean verify(History<Object, Object> history) {
            return runCheck();
        }

        @Override
        public void outputDotFile(String path) { }

        @Override
        public java.util.Map<String, Long> getProfileInfo() {
            return java.util.Map.of("captured_pid", ProcessHandle.current().pid());
        }
    }

    private static CheckerCatalog.Registration sanitizeProbeRegistration() {
        var adapter = HistoryAdapter.of(History.class, SanitizeProbeChecker.class,
                (c, h, ctx) -> c.verify(h));
        var module = new CheckerModule(SanitizeProbeChecker.NAME, SanitizeProbeChecker.class,
                SanitizeProbeChecker::new, Map.<String, HistoryAdapter<?, ?>>of("text", adapter));
        var entry = new CheckerCatalog.Entry("SANITIZE_PROBE_TEST", SanitizeProbeChecker.NAME,
                IsolationLevel.SNAPSHOT_ISOLATION, "SanitizeProbe", CheckerRuntime.JVM,
                ProcessIsolationPolicy.ON_TIMEOUT, List.of("text"), List.of("none"), false);
        return new CheckerCatalog.Registration(entry, module);
    }

    /** Plain DTO payload (not a History or PredicateHistory) for testing custom workerLoader. */
    public static class WorkerPayload {
        public final String text;
        public final long createdPid;

        public WorkerPayload(String text, long createdPid) {
            this.text = text;
            this.createdPid = createdPid;
        }
    }

    public static class WorkerLoaderProbeChecker implements checker.Checker<Object, Object> {
        public static final String NAME = "WorkerLoaderProbe";
        private final java.util.Properties config;
        private java.util.Map<String, Long> profile = new java.util.LinkedHashMap<>();

        public WorkerLoaderProbeChecker(java.util.Properties config) {
            this.config = config;
        }

        boolean verifyPayload(WorkerPayload payload) {
            profile.put("checker_pid", ProcessHandle.current().pid());
            // Checker verifies the payload produced by the adapter's workerLoader in its own JVM.
            return payload != null && payload.text.equals(config.getProperty("probe.expected_text"))
                    && payload.createdPid == ProcessHandle.current().pid();
        }

        @Override
        public boolean verify(History<Object, Object> history) {
            throw new IllegalStateException("WorkerLoaderProbe uses typed adapter input, not register History");
        }

        @Override
        public void outputDotFile(String path) { }

        @Override
        public java.util.Map<String, Long> getProfileInfo() {
            return new java.util.LinkedHashMap<>(profile);
        }
    }

    private static CheckerCatalog.Registration customPayloadRegistration() {
        var adapter = HistoryAdapter.of(WorkerPayload.class, WorkerLoaderProbeChecker.class,
                (c, p, ctx) -> c.verifyPayload(p)).withWorkerLoader(path -> {
            try {
                return new WorkerPayload(java.nio.file.Files.readString(path).strip(), ProcessHandle.current().pid());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        var module = new CheckerModule(WorkerLoaderProbeChecker.NAME, WorkerLoaderProbeChecker.class,
                WorkerLoaderProbeChecker::new, Map.<String, HistoryAdapter<?, ?>>of("worker-custom", adapter));
        var entry = new CheckerCatalog.Entry("WORKER_LOADER_PROBE_TEST", WorkerLoaderProbeChecker.NAME,
                IsolationLevel.SNAPSHOT_ISOLATION, "WorkerLoaderProbe", CheckerRuntime.JVM,
                ProcessIsolationPolicy.ALWAYS, List.of("worker-custom"), List.of("none"), false);
        return new CheckerCatalog.Registration(entry, module);
    }
}
