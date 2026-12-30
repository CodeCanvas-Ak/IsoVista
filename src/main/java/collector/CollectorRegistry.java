package collector;

import collector.H2.H2Collector;
import collector.maria.MariaCollector;
import collector.mysql.MySQLCollector;

import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Explicit JDBC adapter registry; avoids scanning the whole classpath on every run. */
public final class CollectorRegistry {
    static final List<Class<? extends Collector>> TYPES = List.of(
            MariaCollector.class,
            H2Collector.class,
            collector.postgresql.PostgreSQLCollector.class,
            MySQLCollector.class,
            collector.postgresql_reproduce.PostgreSQLCollector.class
    );

    private CollectorRegistry() {
    }

    public static Map<String, Class<? extends Collector>> byName() {
        Map<String, Class<? extends Collector>> collectors = new LinkedHashMap<>();
        for (Class<? extends Collector> type : TYPES) {
            if (!Modifier.isPublic(type.getModifiers()) || Modifier.isAbstract(type.getModifiers())) {
                throw new IllegalArgumentException("Collector type must be public and concrete: " + type.getName());
            }
            try {
                type.getConstructor(Properties.class);
                String name = (String) type.getDeclaredField("NAME").get(null);
                String key = name.toLowerCase(Locale.ROOT);
                Class<? extends Collector> previous = collectors.putIfAbsent(key, type);
                if (previous != null) {
                    throw new IllegalArgumentException("Duplicate db.type " + key + " on " + previous.getName() + " and " + type.getName());
                }
            } catch (ReflectiveOperationException | NullPointerException e) {
                throw new IllegalStateException("Invalid collector registration: " + type.getName(), e);
            }
        }
        return Collections.unmodifiableMap(collectors);
    }
}
