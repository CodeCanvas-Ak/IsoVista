package collector;

import history.History;

import java.util.Properties;

public abstract class RegisterCollector extends Collector<Long, Long> {
    protected RegisterCollector(Properties config) {
        super(config);
    }

    protected static void loadDriver(String driverClass) {
        try {
            Class.forName(driverClass);
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public History<Long, Long> collect(History<Long, Long> history) {
        return collectRegisters(history, this::newClient);
    }

    protected abstract DBClient newClient();

    @Override
    protected void createVariables(long nKey) {
        initializeRegisterRows(nKey);
    }

    @Override
    protected void dropDatabase() {
        dropRegisterTable();
    }
}