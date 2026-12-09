package collector.postgresql_reproduce;

import collector.DBClient;
import history.Operation;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;

public class PostgreSQLClient extends DBClient {
    public PostgreSQLClient(String url, String username, String password) {
        super(url, username, password);
    }

    PostgreSQLClient(String url, String username, String password, String table) {
        super(url, username, password, table);
    }

    @Override
    protected String writeSql() {
        return "INSERT INTO " + table + " (var, val) VALUES (?, ?) ON CONFLICT (var) DO UPDATE SET val = (?)";
    }

    @Override
    protected void bindWrite(PreparedStatement statement, Operation<Long, Long> op) throws SQLException {
        statement.setInt(1, op.getKey().intValue());
        statement.setInt(2, op.getValue().intValue());
        statement.setInt(3, op.getValue().intValue());
    }

    @Override
    protected long missingValue(long key) {
        return 0;
    }

    @Override
    protected void afterOperation() throws InterruptedException {
        Thread.sleep(ThreadLocalRandom.current().nextInt(20));
    }
}
