package collector.postgresql;

import collector.Collector;
import history.History;
import lombok.SneakyThrows;

import java.util.Properties;

public class PostgreSQLCollector extends Collector<Long, Long> {
    public static final String NAME = "POSTGRES-SAVE";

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
        createRegisterTable("SCHEMA", "var BIGINT PRIMARY KEY, val BIGINT NOT NULL");
    }

    @Override
    protected void createVariables(long nKey) {
        initializeRegisterRows(nKey);
    }

    @Override
    protected void dropDatabase() {
        dropRegisterTable();
    }
}
