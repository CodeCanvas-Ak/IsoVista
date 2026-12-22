package history;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import workload.PredicateType;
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
        return PredicateType.handles(type);
    }

    public static PredicateHistory<?> load(String type, Path path) throws IOException {
        return PredicateType.load(type, path);
    }
}
