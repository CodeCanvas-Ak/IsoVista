package util;

import java.util.Locale;

import history.loader.ElleHistoryLoader;
import history.loader.HistoryLoader;
import history.loader.TextHistoryLoader;

public class HistoryLoaderFactory {
    public static HistoryLoader getHistoryLoader(String type) {
        if (type == null) throw new IllegalArgumentException("Unknown history type: null");
        switch (type.toLowerCase(Locale.ROOT)) {
            case "text":
                return new TextHistoryLoader();
            case "elle":
                return new ElleHistoryLoader();
            default:
                throw new IllegalArgumentException("Unknown history type: " + type);
        }
    }
}
