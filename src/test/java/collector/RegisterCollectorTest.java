package collector;

import collector.H2.H2Collector;
import config.Config;
import history.History;
import history.Operation;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RegisterCollectorTest {
    private static final String USER = "sa";

    @Test
    void simultaneousCollectionsDoNotReplaceExistingTables() throws Exception {
        Properties config = testConfig();
        try (Connection fixture = connect(config); var sql = fixture.createStatement()) {
            sql.executeUpdate("CREATE SCHEMA dbtest");
            sql.executeUpdate("CREATE TABLE dbtest.variables (val INT)");
            sql.executeUpdate("INSERT INTO dbtest.variables VALUES (99)");

            var executor = Executors.newFixedThreadPool(2);
            try {
                var first = executor.submit(() -> collect(config, 1));
                var second = executor.submit(() -> collect(config, 1));
                assertEquals(0L, readValue(first.get(10, TimeUnit.SECONDS)));
                assertEquals(0L, readValue(second.get(10, TimeUnit.SECONDS)));
            } finally {
                executor.shutdownNow();
            }

            try (var rows = sql.executeQuery("SELECT val FROM dbtest.variables")) {
                rows.next();
                assertEquals(99, rows.getInt(1));
            }
            assertEquals(1, registerTableCount(fixture));
        }
    }

    @Test
    void failedSessionPropagatesAndReleasesItsTable() throws SQLException {
        Properties config = testConfig();
        try (Connection fixture = connect(config)) {
            var failure = assertThrows(IllegalStateException.class, () -> collect(config, 2));
            assertInstanceOf(SQLException.class, failure.getCause());
            assertEquals(0, registerTableCount(fixture));
            assertEquals(0L, readValue(collect(config, 1)));
            assertEquals(0, registerTableCount(fixture));
        }
    }

    private static Properties testConfig() {
        Properties config = new Properties();
        config.setProperty(Config.DB_URL, "jdbc:h2:mem:collector_" + UUID.randomUUID());
        config.setProperty(Config.DB_USERNAME, USER);
        config.setProperty(Config.DB_PASSWORD, "");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_SERIALIZATION");
        config.setProperty(Config.WORKLOAD_KEY, "1");
        return config;
    }

    private static Connection connect(Properties config) throws SQLException {
        return DriverManager.getConnection(config.getProperty(Config.DB_URL), USER, "");
    }

    private static History<Long, Long> collect(Properties config, long key) {
        var history = new History<Long, Long>();
        var transaction = history.addTransaction(history.addSession(1), 1);
        history.addOperation(transaction, Operation.Type.READ, key, -1L);
        var collector = new H2Collector(config);
        try {
            return collector.collect(history);
        } finally {
            collector.close();
        }
    }

    private static long readValue(History<Long, Long> history) {
        return history.getTransaction(1).getOps().get(0).getValue();
    }

    private static int registerTableCount(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='DBTEST'")) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
