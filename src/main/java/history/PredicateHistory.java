package history;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Ordered observations for bounded SQL experiments, never interchangeable with register histories. */
public abstract class PredicateHistory<E> {
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    public String format;
    public List<E> events;

    public abstract String incompleteReason();
    public abstract Map<String, Object> difference();
    public abstract String diffFile();

    public static boolean handles(String type) {
        return DutyHistory.TYPE.equalsIgnoreCase(type) || TimelineHistory.TYPE.equalsIgnoreCase(type)
                || AuctionHistory.TYPE.equalsIgnoreCase(type)
                || BalanceHistory.TYPE.equalsIgnoreCase(type) || ScanHistory.TYPE.equalsIgnoreCase(type)
                || RangeHistory.TYPE.equalsIgnoreCase(type) || StockLevelHistory.TYPE.equalsIgnoreCase(type);
    }

    public static PredicateHistory<?> load(String type, Path path) throws IOException {
        if (DutyHistory.TYPE.equals(type)) return DutyHistory.load(path);
        if (TimelineHistory.TYPE.equals(type)) return TimelineHistory.load(path);
        if (AuctionHistory.TYPE.equals(type)) return AuctionHistory.load(path);
        if (BalanceHistory.TYPE.equals(type)) return BalanceHistory.load(path);
        if (ScanHistory.TYPE.equals(type)) return ScanHistory.load(path);
        if (RangeHistory.TYPE.equals(type)) return RangeHistory.load(path);
        if (StockLevelHistory.TYPE.equals(type)) return StockLevelHistory.load(path);
        throw new IOException("Unknown predicate history " + type);
    }
}
