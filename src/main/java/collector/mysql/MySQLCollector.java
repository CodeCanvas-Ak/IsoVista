package collector.mysql;

import collector.Collector;
import history.History;
import lombok.SneakyThrows;

import java.util.Properties;

public class MySQLCollector extends Collector<Long, Long> {
    public static final String NAME = "MYSQL";

    static {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    @SneakyThrows
    public MySQLCollector(Properties config) {
        super(config);
    }

    @Override
    public History<Long, Long> collect(History<Long, Long> history) {
        return collectRegisters(history, () -> new MySQLClient(url, username, password, registerTable));
    }

    @Override
    protected void createTable() {
        createRegisterTable("DATABASE", "var BIGINT(64) UNSIGNED NOT NULL PRIMARY KEY, val BIGINT(64) UNSIGNED NOT NULL");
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
