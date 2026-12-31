package checker;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Directed dependency architecture rules backed by bytecode constant-pool references (not ArchUnit,
 * which is absent from the offline m2 repository). Intentionally non-slow and non-native (no @Tag):
 * runs in default non-native `mvn test` (L1) and in `-Pslow-tests` L2 alike.
 *
 * Scope choices are explicit and never enforce global package-cycle bans or package renames:
 * - Core history model: top-level package history (excluding history.loader).
 * - Generic utilities: util package, disallowing checker algorithm packages and run archive package
 *   (assembly/config helpers such as checker.CheckerCatalog and history.loader via factory remain allowed).
 * - Generic orchestration (Main, run package), generic runners (CheckerRunner, IsolatedCheckerRunner,
 *   CheckRequest) and generic scenario dispatch (workload.PredicateType): disallow concrete checker classes.
 */
class LayeredDependencyArchitectureTest {
    private static final Pattern DESCRIPTOR_CLASS = Pattern.compile("L([A-Za-z_$][\\w$]*(?:/[A-Za-z_$][\\w$]*)+);");

    private static Path classesDir() throws Exception {
        Path testClasses = Path.of(LayeredDependencyArchitectureTest.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        Path sibling = testClasses.resolveSibling("classes").normalize();
        if (Files.isDirectory(sibling)) {
            return sibling;
        }
        Path fallback = Path.of("target", "classes").toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(fallback), "Compiled target/classes directory must exist: " + fallback);
        return fallback;
    }

    /** Parses CONSTANT_Class references plus field/method/generic descriptor types from a .class file. */
    static Set<String> referencedInternalNames(Path classFile) throws IOException {
        byte[] data;
        try (InputStream in = Files.newInputStream(classFile)) {
            data = in.readAllBytes();
        }
        assertTrue(data.length >= 10 && (data[0] & 0xFF) == 0xCA && (data[1] & 0xFF) == 0xFE
                && (data[2] & 0xFF) == 0xBA && (data[3] & 0xFF) == 0xBE, "Valid class file magic: " + classFile);

        int cpCount = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
        String[] utf8 = new String[cpCount];
        int[] classNameIdx = new int[cpCount];
        int pos = 10;
        for (int i = 1; i < cpCount; i++) {
            int tag = data[pos++] & 0xFF;
            switch (tag) {
                case 1 -> {
                    int len = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                    pos += 2;
                    utf8[i] = new String(data, pos, len, StandardCharsets.UTF_8);
                    pos += len;
                }
                case 7 -> {
                    classNameIdx[i] = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                    pos += 2;
                }
                case 8, 16, 19, 20 -> pos += 2;
                case 3, 4, 9, 10, 11, 12, 17, 18 -> pos += 4;
                case 5, 6 -> {
                    pos += 8;
                    i++;
                }
                case 15 -> pos += 3;
                default -> throw new IOException("Unknown constant pool tag " + tag + " in " + classFile);
            }
        }

        Set<String> refs = new HashSet<>();
        for (int i = 1; i < cpCount; i++) {
            if (classNameIdx[i] > 0) {
                String name = utf8[classNameIdx[i]];
                if (name == null) continue;
                while (name.startsWith("[")) {
                    name = name.substring(1);
                }
                if (name.startsWith("L") && name.endsWith(";")) {
                    name = name.substring(1, name.length() - 1);
                }
                if (name.contains("/")) {
                    refs.add(name);
                }
            }
            String s = utf8[i];
            if (s != null && s.indexOf('/') >= 0 && s.indexOf('L') >= 0 && s.indexOf(';') >= 0) {
                Matcher m = DESCRIPTOR_CLASS.matcher(s);
                while (m.find()) {
                    refs.add(m.group(1));
                }
            }
        }
        return refs;
    }

    private static Set<Path> classFiles(Path dir, boolean recursive) throws IOException {
        if (!Files.isDirectory(dir)) {
            return Set.of();
        }
        try (Stream<Path> stream = recursive ? Files.walk(dir) : Files.list(dir)) {
            return stream.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".class"))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static String internalNameOf(Path classesDir, Path classFile) {
        String rel = classesDir.relativize(classFile).toString().replace('\\', '/');
        return rel.substring(0, rel.length() - ".class".length());
    }

    /** Concrete checker packages live directly under checker/ except the shared result model package. */
    private static Set<String> concreteCheckerPackages(Path classesDir) throws IOException {
        Set<String> pkgs = new TreeSet<>();
        try (Stream<Path> stream = Files.list(classesDir.resolve("checker"))) {
            for (Path p : stream.filter(Files::isDirectory).toList()) {
                String name = p.getFileName().toString();
                if (!"result".equals(name)) {
                    pkgs.add("checker/" + name);
                }
            }
        }
        assertTrue(pkgs.size() >= 5, "Concrete checker package discovery must not be empty: " + pkgs);
        return pkgs;
    }

    private static List<String> concreteViolations(Path classesDir, Set<Path> scopeFiles,
                                                   Set<String> concretePkgs) throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path classFile : scopeFiles) {
            String owner = internalNameOf(classesDir, classFile);
            for (String ref : referencedInternalNames(classFile)) {
                for (String pkg : concretePkgs) {
                    if (ref.startsWith(pkg + "/")) {
                        violations.add(owner + " -> " + ref);
                        break;
                    }
                }
            }
        }
        return violations.stream().distinct().sorted().toList();
    }

    @Test
    void coreHistoryModelDoesNotDependOnLoadersGeneratorsCollectorsOrScenarioRegistry() throws Exception {
        Path classesDir = classesDir();
        // Non-recursive: only history root package, never history.loader subpackage.
        Set<Path> historyModel = classFiles(classesDir.resolve("history"), false);
        assertTrue(historyModel.size() >= 20, "Core history model class files must be present");

        Set<String> forbiddenPrefixes = Set.of(
                "generator/", "history/loader/", "workload/", "collector/", "checker/");
        List<String> violations = new ArrayList<>();
        for (Path classFile : historyModel) {
            String owner = internalNameOf(classesDir, classFile);
            for (String ref : referencedInternalNames(classFile)) {
                for (String prefix : forbiddenPrefixes) {
                    if (ref.startsWith(prefix)) {
                        violations.add(owner + " -> " + ref);
                    }
                }
            }
        }
        assertEquals(List.of(), violations.stream().distinct().sorted().toList(),
                "Core history model must not depend on loaders, generators, collectors or scenario registries");
    }

    @Test
    void utilPackageDoesNotDependOnAlgorithmInternalsOrResultArchiveClasses() throws Exception {
        Path classesDir = classesDir();
        Set<String> concretePkgs = concreteCheckerPackages(classesDir);
        Set<Path> utilFiles = classFiles(classesDir.resolve("util"), true);
        assertTrue(utilFiles.size() >= 8, "util classes must be present");

        List<String> violations = concreteViolations(classesDir, utilFiles, concretePkgs);
        for (Path classFile : utilFiles) {
            String owner = internalNameOf(classesDir, classFile);
            for (String ref : referencedInternalNames(classFile)) {
                if (ref.startsWith("run/")) {
                    violations.add(owner + " -> " + ref + " (result archive belongs to run layer)");
                }
            }
        }
        assertEquals(List.of(), violations.stream().distinct().sorted().toList(),
                "util must not depend on checker algorithm internals or result-specific archive classes");

        // Relocation invariants: moved classes live at their target packages and are gone from util.
        assertFalse(Files.exists(classesDir.resolve("util/AnomalyInterpreter.class")));
        assertFalse(Files.exists(classesDir.resolve("util/RunRecord.class")));
        assertFalse(Files.exists(classesDir.resolve("util/RuntimeDataSerializer.class")));
        assertTrue(Files.isRegularFile(classesDir.resolve("checker/PolySI/verifier/AnomalyInterpreter.class")));
        assertTrue(Files.isRegularFile(classesDir.resolve("run/RunRecord.class")));
        assertTrue(Files.isRegularFile(classesDir.resolve("run/RuntimeDataSerializer.class")));
    }

    @Test
    void genericOrchestrationRunnersAndScenarioDispatchDoNotDependOnConcreteCheckers() throws Exception {
        Path classesDir = classesDir();
        Set<String> concretePkgs = concreteCheckerPackages(classesDir);

        Set<Path> scope = new HashSet<>();
        Path mainClass = classesDir.resolve("Main.class");
        assertTrue(Files.isRegularFile(mainClass), "Main.class must exist");
        scope.add(mainClass);

        Set<Path> runClasses = classFiles(classesDir.resolve("run"), false);
        assertTrue(runClasses.size() >= 10, "Expected split run package classes to exist");
        scope.addAll(runClasses);

        String[] runnerPrefixes = {
                "checker/result/CheckerRunner",
                "checker/result/IsolatedCheckerRunner",
                "checker/result/CheckRequest",
                "workload/PredicateType",
        };
        for (String prefix : runnerPrefixes) {
            Path dir = classesDir.resolve(prefix).getParent();
            String filePrefix = prefix.substring(prefix.lastIndexOf('/') + 1) + ".class";
            String innerPrefix = prefix.substring(prefix.lastIndexOf('/') + 1) + "$";
            Set<Path> matched = classFiles(dir, false).stream().filter(p -> {
                String fn = p.getFileName().toString();
                return fn.equals(filePrefix) || fn.startsWith(innerPrefix);
            }).collect(Collectors.toSet());
            assertFalse(matched.isEmpty(), "Expected generic runner/dispatch class files for " + prefix);
            scope.addAll(matched);
        }

        List<String> violations = concreteViolations(classesDir, scope, concretePkgs);
        assertEquals(List.of(), violations,
                "Generic orchestration, runners and scenario dispatch must not reference concrete checkers");
    }

    @Test
    void layeredArchitectureContractIsNonSlowAndNonNative() {
        for (Annotation annotation : LayeredDependencyArchitectureTest.class.getAnnotations()) {
            assertNotEquals("Tag", annotation.annotationType().getSimpleName(),
                    "Architecture test must carry no JUnit @Tag so L1 (excludes slow,native) and L2 (-Pslow-tests) both run it");
        }
        for (java.lang.reflect.Method method : LayeredDependencyArchitectureTest.class.getDeclaredMethods()) {
            for (Annotation annotation : method.getAnnotations()) {
                assertNotEquals("Tag", annotation.annotationType().getSimpleName(),
                        "No method-level @Tag on architecture contract methods: " + method.getName());
            }
        }
    }
}
