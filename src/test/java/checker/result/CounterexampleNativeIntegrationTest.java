package checker.result;

import checker.Checker;
import checker.PolySI.PolySI;
import checker.PolySI.PolySER;
import checker.PolySI.verifier.SERVerifier;
import checker.VeriStrong_SER.SMTCheckerSER;
import checker.VeriStrong_SI.SMTCheckerSI;
import config.Config;
import history.History;
import history.loader.TextHistoryLoader;
import org.apache.commons.lang3.tuple.Pair;
import util.AnomalyInterpreter;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@Tag("native")
class CounterexampleNativeIntegrationTest {
    @TempDir
    Path dir;

    private static Path repoRoot() {
        return Path.of(System.getProperty("user.dir"));
    }

    private static History<Long, Long> loadHistory(String caseId) throws Exception {
        Path p = repoRoot().resolve("benchmarks").resolve("regression").resolve(caseId).resolve("history.txt");
        return new TextHistoryLoader().loadHistory(p.toString());
    }

    private static String effectiveClasspath() {
        List<String> entries = new ArrayList<>();
        entries.add(repoRoot().resolve("target").resolve("test-classes").toString());
        entries.add(repoRoot().resolve("target").resolve("classes").toString());
        String surefireCp = System.getProperty("surefire.test.class.path");
        String cp = surefireCp != null && !surefireCp.isBlank() ? surefireCp : System.getProperty("java.class.path");
        for (String part : cp.split(Pattern.quote(java.io.File.pathSeparator))) {
            if (!part.isBlank() && !entries.contains(part)) entries.add(part);
        }
        return String.join(java.io.File.pathSeparator, entries);
    }

    private static String attr(String block, String key) {
        String quoted = key + "=\"";
        int q = block.indexOf(quoted);
        if (q >= 0) {
            int start = q + quoted.length();
            int end = block.indexOf('"', start);
            return end > start ? block.substring(start, end) : "";
        }
        String bare = key + "=";
        int b = block.indexOf(bare);
        if (b >= 0) {
            int start = b + bare.length();
            int end = start;
            while (end < block.length() && !Character.isWhitespace(block.charAt(end)) && block.charAt(end) != ';') end++;
            return block.substring(start, end);
        }
        return "";
    }

    private static Map<String, String> summarizeDot(Path dotPath) throws IOException {
        Map<String, String> nodeOps = new TreeMap<>();
        List<String> inCycle = new ArrayList<>();
        List<String> edgesEvidence = new ArrayList<>();
        Pattern edgePat = Pattern.compile("^\"([^\"]*)\"\\s*->\\s*\"([^\"]*)\"\\s*\\[(.*)\\];?$");
        Pattern nodePat = Pattern.compile("^\"([^\"]*)\"\\s*\\[(.*)\\];?$");

        List<String> lines = Files.readAllLines(dotPath);
        for (String raw : lines) {
            String line = raw.trim();
            Matcher em = edgePat.matcher(line);
            if (em.matches()) {
                String src = em.group(1), dst = em.group(2), block = em.group(3);
                String label = attr(block, "label").replace("\\n", " ").trim();
                String mark = attr(block, "in_cycle");
                String style = attr(block, "style");
                if ("true".equalsIgnoreCase(mark)) {
                    inCycle.add(src + " -> " + dst + " | " + label);
                }
                if (!"dotted".equals(style)) {
                    String rel = attr(block, "relate_to");
                    List<String> relParts = rel.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(rel.split(",\\s*")));
                    Collections.sort(relParts);
                    edgesEvidence.add(src + " -> " + dst + " | label=" + label + " | relate_to=" + String.join(",", relParts)
                            + " | srcOps=" + nodeOps.getOrDefault(src, "") + " | dstOps=" + nodeOps.getOrDefault(dst, ""));
                }
                continue;
            }
            Matcher nm = nodePat.matcher(line);
            if (nm.matches()) {
                nodeOps.put(nm.group(1), attr(nm.group(2), "ops"));
            }
        }
        // Second pass for edge summaries so node operations are available regardless of declaration order.
        edgesEvidence.clear();
        for (String raw : lines) {
            Matcher em = edgePat.matcher(raw.trim());
            if (em.matches()) {
                String src = em.group(1), dst = em.group(2), block = em.group(3);
                if (!"dotted".equals(attr(block, "style"))) {
                    String label = attr(block, "label").replace("\\n", " ").trim();
                    String rel = attr(block, "relate_to");
                    List<String> relParts = rel.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(rel.split(",\\s*")));
                    Collections.sort(relParts);
                    edgesEvidence.add(src + " -> " + dst + " | label=" + label + " | relate_to=" + String.join(",", relParts)
                            + " | srcOps=" + nodeOps.getOrDefault(src, "") + " | dstOps=" + nodeOps.getOrDefault(dst, ""));
                }
            }
        }
        Collections.sort(inCycle);
        Collections.sort(edgesEvidence);
        List<String> ops = new ArrayList<>();
        for (var e : nodeOps.entrySet()) ops.add(e.getKey() + " | ops=" + e.getValue());
        return Map.of(
                "inCycle", String.join("\n", inCycle),
                "edges", String.join("\n", edgesEvidence),
                "ops", String.join("\n", ops)
        );
    }

    /** Sub-JVM entry point: verifies one SMT case in a fresh JVM, writes DOT, and dumps a canonical summary. */
    public static void main(String[] args) throws Exception {
        String kind = args[0];
        Path histPath = Path.of(args[1]);
        Path outDir = Path.of(args[2]);
        Files.createDirectories(outDir);
        History<Long, Long> history = new TextHistoryLoader().loadHistory(histPath.toString());
        Checker<Long, Long> checker;
        if ("SMT_SI".equals(kind)) {
            Properties p = new Properties();
            p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
            checker = new SMTCheckerSI<Long, Long>(p);
        } else if ("SMT_SER".equals(kind)) {
            Properties p = new Properties();
            p.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
            checker = new SMTCheckerSER<Long, Long>(p);
        } else {
            throw new IllegalArgumentException("Unknown checker kind " + kind);
        }
        boolean accepted = checker.verify(history);
        Path dotPath = outDir.resolve("conflict.dot");
        if (!accepted) {
            checker.outputDotFile(dotPath.toString());
        }
        Map<String, String> summary = Files.isRegularFile(dotPath) ? summarizeDot(dotPath) : Map.of("inCycle", "", "edges", "", "ops", "");
        StringBuilder sb = new StringBuilder();
        sb.append("===VERDICT===\n").append(accepted ? "accept" : "reject").append('\n');
        sb.append("===INCYCLE===\n").append(summary.get("inCycle")).append('\n');
        sb.append("===EDGES===\n").append(summary.get("edges")).append('\n');
        sb.append("===OPS===\n").append(summary.get("ops")).append('\n');
        Files.writeString(outDir.resolve("summary.txt"), sb.toString());
    }

    private Map<String, String> runSubJvm(String kind, Path historyFile, Path work, long timeoutSeconds) throws Exception {
        Files.createDirectories(work);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
                javaBin,
                "-Dfile.encoding=UTF-8",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", effectiveClasspath(),
                CounterexampleNativeIntegrationTest.class.getName(),
                kind, historyFile.toString(), work.toString()
        );
        Path logFile = work.resolve("worker.log");
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(repoRoot().toFile())
                .redirectErrorStream(true)
                .redirectOutput(logFile.toFile());
        Process p = pb.start();
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            fail("sub-JVM timed out after " + timeoutSeconds + "s: " + work);
        }
        if (p.exitValue() != 0) {
            String log = Files.readString(logFile);
            fail("sub-JVM exited with " + p.exitValue() + ":\n" + log.substring(Math.max(0, log.length() - 2000)));
        }
        String text = Files.readString(work.resolve("summary.txt"));
        Map<String, String> sections = new HashMap<>();
        String[] keys = {"VERDICT", "INCYCLE", "EDGES", "OPS"};
        for (int i = 0; i < keys.length; i++) {
            String startTag = "===" + keys[i] + "===\n";
            int s = text.indexOf(startTag);
            int e = i + 1 < keys.length ? text.indexOf("===" + keys[i + 1] + "===\n", s) : text.length();
            sections.put(keys[i], text.substring(s + startTag.length(), e).stripTrailing());
        }
        return sections;
    }

    @Test
    void smtRejectWitnessesMatchAcrossIndependentJvms() throws Exception {
        Path siHist = repoRoot().resolve("benchmarks/regression/si-dgraph-reject/history.txt");
        Path serHist = repoRoot().resolve("benchmarks/regression/ser-pg-reject/history.txt");

        for (var pair : List.of(Pair.of("SMT_SI", siHist), Pair.of("SMT_SER", serHist))) {
            String kind = pair.getLeft();
            Path hist = pair.getRight();
            Map<String, String> first = runSubJvm(kind, hist, dir.resolve(kind + "-jvm1"), 240);
            Map<String, String> second = runSubJvm(kind, hist, dir.resolve(kind + "-jvm2"), 240);

            assertEquals("reject", first.get("VERDICT"), kind + " must reject " + hist);
            assertEquals("reject", second.get("VERDICT"), kind + " must reject " + hist);
            assertFalse(first.get("INCYCLE").isEmpty(), kind + " explanation should mark a non-empty cycle for " + hist);

            assertEquals(first.get("INCYCLE"), second.get("INCYCLE"),
                    kind + " marked cycle edge set must be identical across independent JVMs");
            assertEquals(first.get("EDGES"), second.get("EDGES"),
                    kind + " per-edge derivation source (label, relate_to, src/dst ops) must be identical across JVMs");
            assertEquals(first.get("OPS"), second.get("OPS"),
                    kind + " transaction read/write origins must be identical across JVMs");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifiersReuseFirstRoundEvidenceAndFallBackOnlyWhenInsufficient() throws Exception {
        // SER side on a small (50-op) declared reject history.
        History<Long, Long> serHistory = loadHistory("ser-pg-reject");
        Properties serProps = new Properties();
        serProps.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        PolySER<Long, Long> polySER = new PolySER<>(serProps);
        assertFalse(polySER.verify(serHistory), "PolySER must reject ser-pg-reject");

        AnomalyInterpreter.resetSolvePasses();
        Path serDot = dir.resolve("polyser-reused.dot");
        polySER.outputDotFile(serDot.toString());
        assertEquals(0L, AnomalyInterpreter.getSolvePasses(),
                "outputDotFile must reuse first-round conflicts without a second solver pass");
        String serText = Files.readString(serDot);
        assertTrue(serText.contains("digraph") && serText.contains("in_cycle=true"), serText);

        // Fallback path: drop first-round conflicts from a fresh SERVerifier after its audit.
        SERVerifier<Long, Long> serVerifier = new SERVerifier<>(serHistory);
        assertFalse(serVerifier.audit(true));
        Field conflictsField = SERVerifier.class.getDeclaredField("conflicts");
        conflictsField.setAccessible(true);
        conflictsField.set(serVerifier, Pair.of(new ArrayList<>(), new ArrayList<>()));
        AnomalyInterpreter.resetSolvePasses();
        Path serFallbackDot = dir.resolve("polyser-fallback.dot");
        serVerifier.outputDotFile(serFallbackDot.toString());
        assertTrue(AnomalyInterpreter.getSolvePasses() > 0L,
                "insufficient first-round evidence must fall back to a fresh explanation solve");
        String serFallbackText = Files.readString(serFallbackDot);
        assertTrue(serFallbackText.contains("digraph") && serFallbackText.contains("in_cycle=true"), serFallbackText);

        // SI side on declared PolySI reject history.
        History<Long, Long> siHistory = loadHistory("si-dgraph-reject");
        Properties siProps = new Properties();
        siProps.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        PolySI<Long, Long> polySI = new PolySI<>(siProps);
        assertFalse(polySI.verify(siHistory), "PolySI must reject si-dgraph-reject");

        AnomalyInterpreter.resetSolvePasses();
        Path siDot = dir.resolve("polysi-reused.dot");
        polySI.outputDotFile(siDot.toString());
        assertEquals(0L, AnomalyInterpreter.getSolvePasses(),
                "SIVerifier.outputDotFile must reuse first-round conflicts without a second solver pass");
        String siText = Files.readString(siDot);
        assertTrue(siText.contains("digraph") && siText.contains("in_cycle=true"), "SI reused DOT must have a cycle");
    }

}