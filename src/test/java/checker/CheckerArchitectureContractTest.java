package checker;

import history.History;
import history.PredicateHistory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import workload.PredicateType;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Architecture guards for P2: generic orchestration stays decoupled from concrete checkers/workloads. */
class CheckerArchitectureContractTest {

    private static final List<String> GENERIC_SOURCES = List.of(
            "src/main/java/Main.java",
            "src/main/java/checker/result/CheckerRunner.java",
            "src/main/java/checker/result/IsolatedCheckerRunner.java",
            "src/main/java/checker/result/IsolatedCheckerConfig.java",
            "src/main/java/checker/result/CheckRequest.java",
            "src/main/java/checker/result/CheckOutcome.java",
            "src/main/java/regression/RegressionSuite.java",
            "src/main/java/workload/PredicateType.java",
            "src/main/java/checker/CheckerCatalog.java",
            "src/main/java/checker/CheckerModule.java",
            "src/main/java/checker/HistoryAdapter.java",
            "src/main/java/run/RunConfig.java",
            "src/main/java/run/RunArtifacts.java",
            "src/main/java/run/RunPreparer.java",
            "src/main/java/run/RunCollector.java",
            "src/main/java/run/CheckOrchestrator.java",
            "src/main/java/run/RunArchiver.java",
            "src/main/java/run/RunOrchestrator.java"
    );

    private static final List<String> CONCRETE_NAMES = List.of(
            "PolySI", "PolySER", "C4", "C4List", "SMT_SI", "SMT_SER", "SMTCheckerSI", "SMTCheckerSER",
            "NativeSMTChecker", "Viper", "Elle", "ELLE_TCC", "ScanSnapshot", "BalanceSnapshot",
            "TimelineSnapshot", "AuctionSnapshot", "StockSnapshot", "RangeSnapshot"
    );

    private static final List<String> LEGACY_HOOKS = List.of(
            "supportsHistoryType", "verifyDuty(", "verifyRange(", "verifyScan(", "verifyBalance(",
            "verifyTimeline(", "verifyAuction(", "verifyStockLevel(", "rangeLimitation("
    );

    @Test
    void genericOrchestrationSourcesReferenceNoConcreteCheckerTypesOrHooks() throws Exception {
        for (String rel : GENERIC_SOURCES) {
            Path file = resolveRepoFile(rel);
            assertTrue(Files.isRegularFile(file), "missing source file " + file.toAbsolutePath());
            String source = Files.readString(file);
            for (String name : CONCRETE_NAMES) {
                var matcher = Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(source);
                assertFalse(matcher.find(), () -> rel + " must not reference concrete checker " + name);
            }
            for (String hook : LEGACY_HOOKS) {
                assertFalse(source.contains(hook), () -> rel + " must not use legacy polymorphic hook " + hook);
            }
            assertFalse(source.contains("Class.forName(\"checker."), () -> rel + " must not reflectively load checker names");
        }
    }

    @Test
    void publicCheckerInterfaceStaysMinimalAndWorkloadAgnostic() {
        Method[] methods = Checker.class.getDeclaredMethods();
        assertEquals(5, methods.length, "Checker interface must stay at its 5 core methods");
        Set<String> names = new LinkedHashSet<>();
        for (Method method : methods) {
            names.add(method.getName());
            for (Class<?> param : method.getParameterTypes()) {
                assertTrue(param == History.class || param == String.class,
                        "Checker method " + method.getName() + " must not expose workload-specific parameter " + param);
            }
            assertFalse(PredicateHistory.class.isAssignableFrom(method.getReturnType()),
                    "Checker methods must not return workload-specific history types");
        }
        assertEquals(Set.of("verify", "outputDotFile", "getProfileInfo", "counterexampleFormat", "outputCounterexample"),
                names);
    }

    @Test
    void predicateTypeRegistryDependsOnNoCheckerTypes() throws Exception {
        for (Method method : PredicateType.class.getDeclaredMethods()) {
            assertFalse(method.toGenericString().contains("checker."),
                    "PredicateType method must not reference checker package types: " + method);
        }
        for (var field : PredicateType.class.getDeclaredFields()) {
            assertFalse(field.toGenericString().contains("checker."),
                    "PredicateType field must not reference checker package types: " + field);
        }
        String source = Files.readString(resolveRepoFile("src/main/java/workload/PredicateType.java"));
        assertFalse(source.contains("import checker"), "PredicateType must not import checker classes");
    }

    @Test
    @Tag("slow")
    void listCheckersSubprocessOutputs16EntriesWithoutLoadingCheckerImplementations(@TempDir Path dir) throws Exception {
        Path logFile = dir.resolve("classload.log");
        Path outFile = dir.resolve("stdout.txt");
        Path errFile = dir.resolve("stderr.txt");
        List<String> command = new ArrayList<>(List.of(
                javaBinary(), "-Xlog:class+load=info:file=" + logFile.toAbsolutePath(),
                "--enable-native-access=ALL-UNNAMED", "-cp", testClasspath(), "Main", "--list-checkers"));
        Process process = new ProcessBuilder(command)
                .redirectOutput(outFile.toFile()).redirectError(errFile.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "--list-checkers subprocess timed out");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        assertEquals(0, process.exitValue(), () -> "stderr: " + readSafe(errFile));

        String stdout = Files.readString(outFile).trim();
        var array = new com.fasterxml.jackson.databind.ObjectMapper().readTree(stdout);
        assertTrue(array.isArray());
        assertEquals(16, array.size());
        Set<String> configs = new LinkedHashSet<>();
        for (var node : array) configs.add(node.get("config").asText());
        assertEquals(CheckerCatalog.manifestEntries().keySet(), configs);

        assertTrue(Files.isRegularFile(logFile), "class+load log must be produced");
        Set<String> loaded = new LinkedHashSet<>();
        for (String line : Files.readAllLines(logFile)) {
            var m = Pattern.compile("\\[class,load\\]\\s+(\\S+)").matcher(line);
            if (m.find()) loaded.add(m.group(1));
        }
        assertTrue(loaded.contains("Main"), "sanity check: class loading log recorded Main");
        List<String> forbiddenLoaded = new ArrayList<>(List.of(
                "checker.PolySI.PolySI", "checker.PolySI.PolySER", "checker.C4.C4", "checker.NativeSMTChecker",
                "checker.VeriStrong_SI.SMTCheckerSI", "checker.VeriStrong_SER.SMTCheckerSER",
                "checker.Viper.Viper", "checker.elle.Elle", "checker.ScanSnapshot", "checker.BalanceSnapshot",
                "checker.TimelineSnapshot", "checker.AuctionSnapshot", "checker.StockSnapshot", "checker.RangeSnapshot",
                "checker.BuiltinCheckerModules", "checker.PolySI.PolySIModules"));
        for (String className : forbiddenLoaded) {
            assertFalse(loaded.contains(className), "--list-checkers must not load " + className);
        }
    }

    private static String javaBinary() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    static String testClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        for (String source : List.of(System.getProperty("java.class.path", ""),
                System.getProperty("surefire.test.class.path", ""))) {
            for (String part : source.split(Pattern.quote(File.pathSeparator))) {
                if (!part.isEmpty()) entries.add(Paths.get(part).toAbsolutePath().normalize().toString());
            }
        }
        try {
            Path loc = Paths.get(Checker.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            entries.add(loc.toAbsolutePath().normalize().toString());
            Path mainLoc = Paths.get(CheckerArchitectureContractTest.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            entries.add(mainLoc.toAbsolutePath().normalize().toString());
        } catch (Exception ignored) { }
        return String.join(File.pathSeparator, entries);
    }

    private static Path resolveRepoFile(String rel) {
        Path direct = Paths.get(rel);
        if (Files.exists(direct)) return direct;
        Path parent = Paths.get("..").resolve(rel);
        if (Files.exists(parent)) return parent;
        return direct;
    }

    private static String readSafe(Path file) {
        try { return Files.readString(file); } catch (Exception e) { return e.toString(); }
    }
}
