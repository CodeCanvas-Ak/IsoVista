package regression;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Fast contract tests for the RegressionSuite runner itself. Full declared verdicts run once per
 * merge in Docker Image CI via {@code RegressionSuite --strict}, not duplicated inside Maven.
 */
class RegressionSuiteTest {
    @TempDir
    Path root;

    @Test
    void caseJsonRoundTripPreservesAllManifestFields() throws IOException {
        Path manifestRoot = Path.of("benchmarks", "regression");
        List<Path> manifests;
        try (var entries = Files.list(manifestRoot)) {
            manifests = entries.map(p -> p.resolve("case.yaml")).filter(Files::isRegularFile).sorted().collect(Collectors.toList());
        }
        assertFalse(manifests.isEmpty(), "benchmarks/regression manifests must be present for the contract test");
        for (Path manifest : manifests) {
            RegressionCase original = RegressionSuite.loadCase(manifest);
            Path snapshot = root.resolve(original.getId().replace('/', '_') + ".json");
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(snapshot.toFile(), original);
            assertEquals(original, RegressionSuite.loadCaseJson(snapshot), "round-trip mismatch for " + manifest);
        }
    }

    @Test
    void pythonHashSeedDefaultsToPinnedValueAndRespectsExplicitOverride() {
        assertEquals("1", RegressionSuite.effectivePythonHashSeed(java.util.Map.of()));
        assertEquals("1", RegressionSuite.effectivePythonHashSeed(java.util.Map.of("PYTHONHASHSEED", " ")));
        assertEquals("7", RegressionSuite.effectivePythonHashSeed(java.util.Map.of("PYTHONHASHSEED", "7")));
    }

    @Test
    void interleaveByGroupSpreadsGroupsDeterministicallyAndPreservesEveryItem() {
        List<String> input = java.util.Arrays.asList("viper-1", "viper-2", "viper-3", "polysi-1", "c4-1", "c4-2");
        List<String> ordered = RegressionSuite.interleaveByGroup(input, s -> s.split("-")[0]);
        assertEquals(List.of("c4-1", "polysi-1", "viper-1", "c4-2", "viper-2", "viper-3"), ordered);
        assertEquals(input.stream().sorted().collect(Collectors.toList()),
                ordered.stream().sorted().collect(Collectors.toList()));
        assertEquals(ordered, RegressionSuite.interleaveByGroup(input, s -> s.split("-")[0]));
        assertEquals(List.of(), RegressionSuite.interleaveByGroup(List.<String>of(), s -> s));
    }

    @Test
    void requirementEnvironmentSnapshotRoundTripsAndIgnoresMalformedEntries() {
        var availability = java.util.Map.of("native-monosat", true, "python3", true, "viper", false);
        assertEquals(availability, RegressionSuite.parseRequirementEnv(RegressionSuite.encodeRequirements(availability)));
        assertEquals(java.util.Map.of("python3", true), RegressionSuite.parseRequirementEnv("python3=1;bad entry=1;viper=2;;x"));
        assertTrue(RegressionSuite.parseRequirementEnv(null).isEmpty());
        assertEquals("viper", availability.entrySet().stream()
                .filter(e -> !e.getValue()).findFirst().map(java.util.Map.Entry::getKey).orElse(null));
    }

    @Test
    void classifiesOutcomesFiltersAndRunsDeterministicallyAcrossJobCounts() throws IOException {
        writeCase("alpha-ok", "accept", "");
        writeCase("beta-mismatch", "reject", "");
        writeCase("gamma-skip", "accept", "    requires: [missing-requirement-for-runner-test]\n");

        Set<Path> tmpBefore = regressionTempFiles();
        List<CaseResult> parallelResults = RegressionSuite.run(root, false, null, 3);
        assertEquals(List.of(
                        "alpha-ok|ok|accept|accept",
                        "beta-mismatch|mismatch|accept|reject",
                        "gamma-skip|skipped|-|accept"),
                summary(parallelResults), "parallel execution must preserve outcomes and sorted result order");

        List<CaseResult> probe = RegressionSuite.run(root, true, "beta-", 2);
        assertEquals(1, probe.size());
        assertEquals("beta-mismatch", probe.get(0).getCaseId());
        assertEquals("-", probe.get(0).getExpected());
        assertEquals(CaseResult.OK, probe.get(0).getOutcome());

        assertThrows(IllegalArgumentException.class, () -> RegressionSuite.run(root, false, null, 0));
        assertEquals(tmpBefore, regressionTempFiles(), "forked check temp files must be removed");
    }

    private static List<String> summary(List<CaseResult> results) {
        return results.stream()
                .map(r -> r.getCaseId() + "|" + r.getOutcome() + "|" + r.getActual() + "|" + r.getExpected())
                .collect(Collectors.toList());
    }

    private static Set<Path> regressionTempFiles() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        try (var entries = Files.list(tmp)) {
            return entries.filter(p -> p.getFileName().toString().startsWith("isovista-regression-"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .collect(Collectors.toSet());
        }
    }

    private void writeCase(String directoryName, String verdict, String requiresLine) throws IOException {
        Path caseDir = Files.createDirectories(root.resolve(directoryName));
        Files.writeString(caseDir.resolve("history.txt"), "w(1,1,0,10)\nr(1,1,1,20)\n");
        Files.writeString(caseDir.resolve("case.yaml"), String.join("\n",
                "schema_version: 1",
                "id: " + directoryName,
                "kind: regression",
                "model: kv-rw",
                "history: history.txt",
                "checks:",
                "  - checker: C4",
                "    isolation: READ_COMMITTED",
                "    verdict: " + verdict,
                "    timeout_ms: 30000",
                requiresLine,
                ""));
    }
}
