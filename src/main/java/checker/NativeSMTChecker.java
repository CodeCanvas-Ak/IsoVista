package checker;
import checker.PolySI.verifier.Utils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.History;
import history.Transaction;
import history.loader.ElleHistoryLoader;
import history.serializer.ElleTextHistorySerializer;
import history.serializer.TextHistorySerializer;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Per-run input, profile and internal consistency checks shared by both native adapters. */
@Slf4j
public abstract class NativeSMTChecker<VarType, ValType> implements Checker<VarType, ValType> {
    private Map<String, Long> profile = Map.of();

    private final Properties config;

    private History<VarType, ValType> history;
    private Transaction<VarType, ValType> satisfyINT;

    protected NativeSMTChecker(Properties config) {
        this.config = config;
    }

    /** Constructor configuration of this instance (used to configure isolated worker instances). */
    public Properties getConfig() {
        return config;
    }

    protected abstract boolean solve(String path, String historyType, String profilePath);

    protected void loadSolverLibrary() {
        System.loadLibrary("monosat");
    }

    protected abstract String explain(History<VarType, ValType> input, boolean elle);

    protected boolean violatesRegisterIsolation(History<VarType, ValType> input) {
        return false;
    }

    protected boolean confirmRegisterAcceptance(History<VarType, ValType> input) {
        return true;
    }

    @Override
    @SneakyThrows
    public final boolean verify(History<VarType, ValType> history) {
        profile = Map.of();
        String historyType = config.getProperty(Config.HISTORY_TYPE, Config.DEFAULT_HISTORY_TYPE);
        boolean elle = "elle".equalsIgnoreCase(historyType);
        this.history = elle ? history.withElleInitialization() : history;
        satisfyINT = null;
        Path directory = Files.createTempDirectory("isovista-smt-");
        Path input = directory.resolve("history.txt");
        Path perf = directory.resolve("perf.json");
        try {
            if (elle) {
                new ElleTextHistorySerializer().serializeHistory(
                        (History<Integer, ElleHistoryLoader.ElleValue>) this.history, input.toString());
            } else {
                new TextHistorySerializer().serializeForNative((History<Long, Long>) history, input.toString());
            }
            satisfyINT = Utils.verifyInternalConsistency(this.history);
            if (satisfyINT != null || (!elle && violatesRegisterIsolation(this.history))) {
                return false;
            }
            loadSolverLibrary();
            boolean accepted = solve(input.toString(), historyType, perf.toString());
            if (Files.isRegularFile(perf)) {
                try {
                    profile = new ObjectMapper().readValue(perf.toFile(), new TypeReference<Map<String, Long>>() {});
                } catch (java.io.IOException e) {
                    log.warn("Invalid SMT profile {}: {}", perf, e.getMessage());
                }
            }
            return accepted && (elle || confirmRegisterAcceptance(this.history));
        } finally {
            FileUtils.deleteQuietly(directory.toFile());
        }
    }

    @Override
    @SneakyThrows
    public void outputDotFile(String path) {
        if (satisfyINT != null) {
            Files.writeString(Path.of(path), Utils.intConflictToDot(satisfyINT));
            return;
        }
        if (this.history == null) {
            return;
        }
        var dotOutputStr = explain(this.history, "elle".equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE)));
        Files.writeString(Path.of(path), dotOutputStr);
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return profile;
    }
}
