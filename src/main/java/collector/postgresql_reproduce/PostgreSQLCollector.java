package collector.postgresql_reproduce;

import collector.Collector;
import history.History;
import lombok.SneakyThrows;

import java.util.Properties;

public class PostgreSQLCollector extends Collector<Long, Long> {
    public static final String NAME = "POSTGRES";

    static {
        try {
            Class.forName("org.postgresql.Driver");
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    @SneakyThrows
    public PostgreSQLCollector(Properties config) {
        super(config);
    }

    @Override
    public History<Long, Long> collect(History<Long, Long> history) {
        return collectRegisters(history, () -> new PostgreSQLClient(url, username, password, registerTable));
    }

    @Override
    protected void createTable() {
        createRegisterTable("SCHEMA", "var INT PRIMARY KEY, val INT");
    }

    @Override
    protected void createVariables(long nKey) {
        // This workload uses upserts instead of pre-populated registers.
    }

    @Override
    protected void dropDatabase() {
        dropRegisterTable();
    }
}
