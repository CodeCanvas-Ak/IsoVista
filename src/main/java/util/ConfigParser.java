package util;

import checker.CheckerCatalog;
import checker.IsolationLevel;
import org.apache.commons.lang3.tuple.Pair;

public class ConfigParser {
    public static String[] parseListString(String input) {
        if (!input.startsWith("[") || !input.endsWith("]")) {
            throw new RuntimeException("List string format error");
        }
        input = input.replace("[", "").replace("]", "")
                .replace(" ", "").replace("'", "");
        return input.split(",");
    }

    public static Pair<String, IsolationLevel> parseIsolationConfig(String isolationConfig) {
        var entry = CheckerCatalog.require(isolationConfig);
        return Pair.of(entry.getChecker(), entry.getIsolation());
    }

    public static String getCheckerIsolationAbbreviation(String checkerIsolation) {
        return CheckerCatalog.label(checkerIsolation);
    }
}
