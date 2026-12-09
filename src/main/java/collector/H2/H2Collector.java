package collector.H2;

import collector.Collector;
import history.History;
import lombok.SneakyThrows;

import java.util.Properties;
public class H2Collector extends Collector<Long, Long> {
    public static final String NAME = "H2";

    static {
        try {
            Class.forName("org.h2.Driver");
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    @SneakyThrows
    public H2Collector(Properties config) {
        super(config);
    }

    @Override
    public History<Long, Long> collect(History<Long, Long> history) {
        return collectRegisters(history, () -> new H2Client(url, username, password, registerTable));
    }

    @Override
    protected void createTable() {
        createRegisterTable("SCHEMA", "var BIGINT NOT NULL PRIMARY KEY, val BIGINT NOT NULL");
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
