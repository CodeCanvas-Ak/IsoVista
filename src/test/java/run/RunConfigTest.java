package run;

import config.Config;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** Non-slow, non-native contract tests for immutable typed RunConfig. */
class RunConfigTest {
    private static Properties baseProps() {
        Properties p = new Properties();
        p.setProperty(Config.DB_TYPE, "POSTGRESQL");
        p.setProperty(Config.HISTORY_TYPE, "TEXT");
        p.setProperty(Config.CHECKER_ISOLATION, "[SNAPSHOT_ISOLATION,SERIALIZABLE]");
        p.setProperty(Config.CHECKER_TIMEOUT_MS, "12345");
        p.setProperty("db.password", "top-secret-pw");
        return p;
    }

    @Test
    void sourceMutationsAfterSnapshotDoNotChangeImmutableRunConfig() {
        Properties source = baseProps();
        RunConfig config = RunConfig.from(source, false, Path.of("schedule.json"), true);
        assertEquals("POSTGRESQL", config.getDatabaseType());
        assertEquals("text", config.getHistoryType());
        assertEquals(12345L, config.getCheckerTimeoutMs());
        assertTrue(config.isNoTrace());
        assertFalse(config.isCollectOnly());
        assertEquals(2, config.getCheckerSelections().size());

        source.setProperty(Config.DB_TYPE, "MYSQL");
        source.setProperty(Config.CHECKER_TIMEOUT_MS, "999");
        source.remove(Config.CHECKER_ISOLATION);

        assertEquals("POSTGRESQL", config.getDatabaseType(), "snapshot must be independent of source Properties");
        assertEquals(12345L, config.getCheckerTimeoutMs());
        assertEquals(2, config.getCheckerSelections().size());
        assertThrows(UnsupportedOperationException.class, () -> config.getCheckerSelections().add("X"));
    }

    @Test
    void copyPropertiesGivesIndependentLegacyViewsForEachCaller() {
        RunConfig config = RunConfig.from(baseProps(), false, null, false);
        Properties first = config.copyProperties();
        first.setProperty(Config.DB_TYPE, "H2");
        first.remove(Config.CHECKER_ISOLATION);

        Properties second = config.copyProperties();
        assertEquals("POSTGRESQL", second.getProperty(Config.DB_TYPE));
        assertNotNull(second.getProperty(Config.CHECKER_ISOLATION));
        assertEquals("POSTGRESQL", config.getDatabaseType());

        Properties overrides = config.copyProperties();
        overrides.setProperty(Config.DB_TYPE, "H2");
        RunConfig derived = config.withOverrides(overrides);
        assertEquals("H2", derived.getDatabaseType());
        assertEquals("POSTGRESQL", config.getDatabaseType(), "withOverrides must not mutate original config");
    }

    @Test
    void collectOnlyNeverPreparesCheckerSelectionsOrTimeoutsAndNeedsNoIsolation() {
        Properties props = new Properties();
        props.setProperty(Config.DB_TYPE, "NONE");
        props.setProperty("workload.skipgeneration", "true");
        RunConfig config = RunConfig.from(props, true, null, false);
        assertTrue(config.isCollectOnly());
        assertTrue(config.isSkipGeneration());
        assertTrue(config.getCheckerSelections().isEmpty(), "collect-only must not schedule any checker");
        assertEquals(0L, config.getCheckerTimeoutMs(), "collect-only must never run verification timeouts");

        Properties timed = new Properties();
        timed.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        timed.setProperty(Config.CHECKER_TIMEOUT_MS, "5000");
        RunConfig collectFromTimed = RunConfig.from(timed, true, null, false);
        assertEquals(0L, collectFromTimed.getCheckerTimeoutMs());
        assertTrue(collectFromTimed.getCheckerSelections().isEmpty());
    }

    @Test
    void nonCollectRunStillRequiresCheckerSelection() {
        Properties props = new Properties();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> RunConfig.from(props, false, null, false));
        assertTrue(ex.getMessage().contains("checker.isolation"));
    }
}
