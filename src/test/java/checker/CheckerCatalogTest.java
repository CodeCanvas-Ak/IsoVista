package checker;

import checker.result.CheckRequest;
import checker.result.IsolatedCheckerConfig;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.History;
import history.Operation;
import org.junit.jupiter.api.Test;
import util.ConfigParser;
import util.Profiler;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class CheckerCatalogTest {
    @Test
    void explicitModuleListMatchesClasspathScan() {
        Set<Class<?>> productionTopLevel = new org.reflections.Reflections("checker").getSubTypesOf(Checker.class).stream()
                .filter(c -> !c.isMemberClass())
                .filter(c -> Modifier.isPublic(c.getModifiers()) && !Modifier.isAbstract(c.getModifiers()))
                .collect(Collectors.toSet());
        var modules = BuiltinCheckerModules.all();
        Set<Class<?>> moduleClasses = modules.stream().map(CheckerModule::getCheckerClass).collect(Collectors.toSet());
        assertEquals(modules.size(), moduleClasses.size(), "each built-in module must declare a distinct checker class");
        assertEquals(13, moduleClasses.size());
        Set<Class<?>> expected = new HashSet<>(moduleClasses);
        // C4List is an internal delegation target of C4 (not a standalone manifest module).
        expected.add(checker.C4.C4List.class);
        assertEquals(expected, productionTopLevel,
                "every public top-level Checker class in package checker must be a module (or documented internal delegate)");
        // Any nested test stub checker must never be an implicit catalog module.
        assertDoesNotThrow(CheckerCatalog::validateStartupBindings);
    }

    @Test
    void legacyKeysLabelsAndImplementationsStayAligned() throws Exception {
        String[][] expected = {
                {"READ_COMMITTED", "C4", "READ_COMMITTED", "RC"},
                {"REPEATABLE_READ", "C4", "REPEATABLE_READ", "RR"},
                {"READ_ATOMICITY", "C4", "READ_ATOMICITY", "RA"},
                {"TRANSACTIONAL_CAUSAL_CONSISTENCY", "C4", "CAUSAL_CONSISTENCY", "TCC"},
                {"SNAPSHOT_ISOLATION", "PolySI", "SNAPSHOT_ISOLATION", "PolySI"},
                {"SERIALIZABLE", "SMT_SER", "SERIALIZABLE", "SER"},
                {"POLYSI+_SNAPSHOT_ISOLATION", "SMT_SI", "SNAPSHOT_ISOLATION", "PolySI+"},
                {"VIPER_SNAPSHOT_ISOLATION", "Viper", "SNAPSHOT_ISOLATION", "Viper"},
                {"TIMELINE_SNAPSHOT_ISOLATION", "TimelineSnapshot", "SNAPSHOT_ISOLATION", "TimelineSI"},
                {"AUCTION_SNAPSHOT_ISOLATION", "AuctionSnapshot", "SNAPSHOT_ISOLATION", "AuctionSI"},
                {"BALANCE_SNAPSHOT_ISOLATION", "BalanceSnapshot", "SNAPSHOT_ISOLATION", "BalanceSI"},
                {"SCAN_SNAPSHOT_ISOLATION", "ScanSnapshot", "SNAPSHOT_ISOLATION", "ScanSI"},
                {"STOCK_SNAPSHOT_ISOLATION", "StockSnapshot", "SNAPSHOT_ISOLATION", "StockSI"},
                {"RANGE_SNAPSHOT_ISOLATION", "RangeSnapshot", "SNAPSHOT_ISOLATION", "RangeSI"},
                {"ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY", "ELLE_TCC", "CAUSAL_CONSISTENCY", "ELLE_TCC"},
                {"POLYSI_SERIALIZABLE", "PolySER", "SERIALIZABLE", "PolySER"}
        };
        assertEquals(expected.length, new ObjectMapper().readTree(CheckerCatalog.toJson()).size());
        assertEquals(expected.length, CheckerCatalog.manifestEntries().size());
        List<String> allFormats = List.of("text", "elle", "range", "stock-level", "ycsb-scan",
                "smallbank-balance", "rubis-bid", "twitter-timeline", "doctor-duty");
        for (String[] row : expected) {
            var resolved = ConfigParser.parseIsolationConfig(row[0]);
            assertEquals(row[1], resolved.getLeft());
            assertEquals(row[2], resolved.getRight().name());
            assertEquals(row[3], ConfigParser.getCheckerIsolationAbbreviation(row[0]));
            var entry = CheckerCatalog.require(row[0]);
            assertEquals(row[1], entry.getChecker(), row[0]);
            assertEquals(IsolationLevel.valueOf(row[2]), entry.getIsolation(), row[0]);
            assertNotNull(entry.getRuntime(), row[0]);
            assertNotNull(entry.getProcessIsolation(), row[0]);
            for (String format : entry.getFormats()) {
                var binding = CheckerCatalog.findBinding(row[0], format);
                assertNotNull(binding, row[0] + "/" + format);
                assertEquals(entry, binding.getEntry());
                assertEquals(format, binding.getFormat());
                var config = new Properties();
                config.setProperty(Config.CHECKER_ISOLATION, row[2]);
                config.setProperty(Config.ELLE_PLOT, "false");
                var effective = IsolatedCheckerConfig.forChecker(config, entry.getIsolation(), format);
                var first = binding.getModule().getFactory().create(effective);
                var second = binding.getModule().getFactory().create(effective);
                assertNotNull(first);
                assertNotSame(first, second, "explicit factory must return a fresh instance per call");
                assertTrue(binding.getModule().getCheckerClass().isInstance(first));
                assertTrue(entry.getCounterexamples().contains(first.counterexampleFormat()), row[0]);
            }
            for (String format : allFormats) {
                if (!entry.getFormats().contains(format)) {
                    assertNull(CheckerCatalog.findBinding(row[0], format), row[0] + " should not bind " + format);
                    try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                            .selectionKey(row[0]).format(format).input(new History<>()).timeoutMs(0L).build())) {
                        assertEquals(CheckerStatus.SKIPPED, outcome.getResult().getStatus(), row[0] + "/" + format);
                        assertNotNull(outcome.getResult().getSkippedReason());
                        assertNull(outcome.getResult().getError());
                    }
                }
            }
        }
        assertEquals("custom", ConfigParser.getCheckerIsolationAbbreviation("custom"));
        assertThrows(IllegalArgumentException.class, () -> ConfigParser.parseIsolationConfig("PolySI+"));
    }

    @Test
    void invalidConfigurationsFailBeforeExecution() throws Exception {
        var mapper = new ObjectMapper();
        var entry = mapper.readTree(CheckerCatalog.toJson()).get(0);
        String duplicate = "[" + entry + "," + entry + "]";
        assertThrows(IllegalArgumentException.class, () -> parse(duplicate));
        String invalid = "[" + entry.toString().replace("\"registerComparison\":false", "\"registerComparison\":true") + "]";
        assertThrows(IllegalArgumentException.class, () -> parse(invalid));
        assertThrows(IllegalArgumentException.class, () -> parse("[]"));
        String upperFormat = "[" + entry.toString().replace("\"formats\":[\"text\",\"elle\"]", "\"formats\":[\"TEXT\"]")
                .replace("\"formats\":[\"text\"]", "\"formats\":[\"TEXT\"]") + "]";
        if (upperFormat.contains("TEXT")) {
            assertThrows(IllegalArgumentException.class, () -> parse(upperFormat));
        }

        var polyModule = BuiltinCheckerModules.all().stream()
                .filter(m -> m.getName().equals("PolySI")).findFirst().orElseThrow();
        var polyEntry = new CheckerCatalog.Entry("SYNTHETIC_POLYSI", "PolySI", IsolationLevel.SNAPSHOT_ISOLATION,
                "PolySI", CheckerRuntime.NATIVE, ProcessIsolationPolicy.ON_TIMEOUT,
                List.of("text"), List.of("dot"), false);
        // Duplicate selection key of an existing manifest entry is rejected.
        var duplicateEntry = new CheckerCatalog.Entry("SNAPSHOT_ISOLATION", "PolySI", IsolationLevel.SNAPSHOT_ISOLATION,
                "PolySI", CheckerRuntime.NATIVE, ProcessIsolationPolicy.ON_TIMEOUT,
                List.of("text"), List.of("dot"), false);
        assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.register(duplicateEntry, polyModule));
        // Duplicate module name backed by a different module instance is rejected.
        var impostorModule = new CheckerModule("PolySI", polyModule.getCheckerClass(),
                polyModule.getFactory(), polyModule.getFormats());
        assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.register(polyEntry, impostorModule));

        var declaredTwo = new CheckerCatalog.Entry("SYNTH_TWO", "SynthMod", IsolationLevel.SNAPSHOT_ISOLATION,
                "SynthMod", CheckerRuntime.JVM, ProcessIsolationPolicy.NEVER, List.of("text", "elle"),
                List.of("none"), false);
        var synthModule = new CheckerModule("SynthMod", polyModule.getCheckerClass(),
                polyModule.getFactory(), Map.of("text", HistoryAdapter.of(History.class,
                        polyModule.getCheckerClass(), (c, h, ctx) -> true)));
        var errorMissing = assertThrows(IllegalArgumentException.class,
                () -> CheckerCatalog.validateRegistration(declaredTwo, synthModule));
        assertTrue(errorMissing.getMessage().contains("elle"), errorMissing.getMessage());
        var errorExtra = assertThrows(IllegalArgumentException.class,
                () -> CheckerCatalog.validateRegistration(declaredTwo, new CheckerModule("SynthMod",
                        polyModule.getCheckerClass(), polyModule.getFactory(), Map.of(
                                "text", HistoryAdapter.of(History.class, polyModule.getCheckerClass(), (c, h, ctx) -> true),
                                "elle", HistoryAdapter.of(History.class, polyModule.getCheckerClass(), (c, h, ctx) -> true),
                                "range", HistoryAdapter.of(History.class, polyModule.getCheckerClass(), (c, h, ctx) -> true)))));
        assertTrue(errorExtra.getMessage().contains("range"), errorExtra.getMessage());
        var wrongName = new CheckerModule("OtherMod", polyModule.getCheckerClass(), polyModule.getFactory(), synthModule.getFormats());
        assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.validateRegistration(declaredTwo, wrongName));
        assertThrows(IllegalArgumentException.class, () -> CheckerCatalog.validateRegistration(polyEntry, null));
    }

    @Test
    void registerHandleIsIdempotentAndRestoresState() throws Exception {
        String key = "TEMP_REGISTER_CLOSE_TEST";
        var realModule = new CheckerModule("TempCloseModule", PublicProbeChecker.class, PublicProbeChecker::new,
                Map.<String, HistoryAdapter<?, ?>>of("text", HistoryAdapter.of(History.class,
                        PublicProbeChecker.class, (c, h, ctx) -> true)));
        var entry = new CheckerCatalog.Entry(key, "TempCloseModule", IsolationLevel.SNAPSHOT_ISOLATION,
                "TempCloseModule", CheckerRuntime.JVM, ProcessIsolationPolicy.NEVER, List.of("text"),
                List.of("none"), false);
        assertNull(CheckerCatalog.find(key));
        var handle = CheckerCatalog.register(entry, realModule);
        assertNotNull(CheckerCatalog.find(key));
        assertNotNull(CheckerCatalog.findBinding(key, "text"));
        handle.close();
        handle.close(); // idempotent
        assertNull(CheckerCatalog.find(key));
        assertNull(CheckerCatalog.findBinding(key, "text"));
        // After close the same module name can be registered again cleanly.
        try (var second = CheckerCatalog.register(entry, new CheckerModule("TempCloseModule",
                PublicProbeChecker.class, PublicProbeChecker::new, realModule.getFormats()))) {
            assertNotNull(CheckerCatalog.find(key));
        }
        assertNull(CheckerCatalog.find(key));
    }

    public static class PublicProbeChecker implements Checker<Object, Object> {
        public PublicProbeChecker(Properties config) {}
        @Override public boolean verify(History<Object, Object> history) { return true; }
        @Override public void outputDotFile(String path) {}
        @Override public Map<String, Long> getProfileInfo() { return Map.of(); }
    }

    @Test
    void serialAdapterDistinguishesUnsupportedAndAmbiguousInput() {
        String key = "POLYSI_SERIALIZABLE";
        var type = CheckerCatalog.require(key);
        var checkerClass = CheckerCatalog.findBinding(key, "text").getModule().getCheckerClass();
        assertEquals("PolySER", type.getChecker());
        assertTrue(checkerClass.getName().contains("PolySER"));
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        config.setProperty(Config.HISTORY_TYPE, "text");
        var checker = CheckerCatalog.findBinding(key, "text").getModule().getFactory().create(config);
        var history = new History<Long, Long>();
        var transaction = history.addTransaction(history.addSession(1), 1);
        history.addOperation(transaction, Operation.Type.WRITE, 1L, 2L);
        history.addOperation(transaction, Operation.Type.WRITE, 1L, 2L);
        var profiler = Profiler.getInstance();
        int constructionBeforeSkip = profiler.getCounter("ONESHOT_CONS");
        int consistencyBeforeSkip = profiler.getCounter("SER_VERIFY_INT");
        assertEquals(CheckerStatus.SKIPPED, CheckerRunner.run(checker, IsolationLevel.SERIALIZABLE,
                key, config, history, "elle", "abc", 0).getStatus());
        assertEquals(constructionBeforeSkip, profiler.getCounter("ONESHOT_CONS"),
                "unsupported format must skip without touching solver construction");
        assertEquals(consistencyBeforeSkip, profiler.getCounter("SER_VERIFY_INT"),
                "unsupported format must skip without running serial verification");
        var failed = CheckerRunner.run(checker, IsolationLevel.SERIALIZABLE,
                key, config, history, "text", "abc", 0);
        assertEquals(CheckerStatus.ERROR, failed.getStatus());
        assertTrue(failed.getError().contains("unique write values"), failed.getError());
        assertEquals(consistencyBeforeSkip + 1, profiler.getCounter("SER_VERIFY_INT"));
        assertEquals(constructionBeforeSkip + 1, profiler.getCounter("ONESHOT_CONS"));
    }

    private static void parse(String json) throws Exception {
        CheckerCatalog.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}
