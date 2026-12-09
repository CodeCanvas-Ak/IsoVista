package collector;

import history.Operation;
import history.Session;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;

@Slf4j
public abstract class DBClient implements AutoCloseable {
    protected String url;
    protected String username;
    protected String password;
    protected Connection connection;
    protected int maxRestartTimes = 1000;
    protected final String table;

    public DBClient(String url, String username, String password) {
        this(url, username, password, "dbtest.variables");
    }

    @SneakyThrows
    protected DBClient(String url, String username, String password, String table) {
        this.url = url;
        this.username = username;
        this.password = password;
        this.table = table;
        this.connection = DriverManager.getConnection(url, username, password);
    }

    @SneakyThrows
    public void execSession(Session<Long, Long> session, IsolationLevel isolationLevel) {
        connection.setAutoCommit(false);
        connection.setTransactionIsolation(isolationLevel.getConstant());

        try (var read = connection.prepareStatement("SELECT val FROM " + table + " WHERE var=?");
             var write = connection.prepareStatement(writeSql())) {
            for (var transaction : session.getTransactions()) {
                for (int attempt = 0; !transaction.isSuccess() && attempt < maxRestartTimes; attempt++) {
                    try {
                        for (var op : transaction.getOps()) {
                            if (op.getType() == Operation.Type.WRITE) {
                                bindWrite(write, op);
                                write.executeUpdate();
                            } else {
                                read.setLong(1, op.getKey());
                                try (var rows = read.executeQuery()) {
                                    op.setValue(rows.next() ? rows.getLong(1) : missingValue(op.getKey()));
                                }
                            }
                            afterOperation();
                        }
                        connection.commit();
                        transaction.setSuccess(true);
                        log.trace("transaction {} success", transaction.getId());
                    } catch (SQLException e) {
                        try {
                            connection.rollback();
                        } catch (SQLException rollbackFailure) {
                            e.addSuppressed(rollbackFailure);
                            throw e;
                        }
                        if (!canRetry(e)) {
                            throw e;
                        }
                    }
                }
                if (!transaction.isSuccess()) {
                    log.warn("transaction {} aborted after {} attempts", transaction.getId(), maxRestartTimes);
                }
            }
        }
    }

    protected String writeSql() {
        return "UPDATE " + table + " SET val=? WHERE var=?";
    }

    protected void bindWrite(PreparedStatement statement, Operation<Long, Long> op) throws SQLException {
        statement.setLong(1, op.getValue());
        statement.setLong(2, op.getKey());
    }

    protected long missingValue(long key) throws SQLException {
        throw new SQLException("Register was not found: " + key);
    }

    protected void afterOperation() throws InterruptedException {
    }

    private static boolean canRetry(SQLException e) {
        String state = e.getSQLState();
        return e instanceof SQLTransactionRollbackException || (state != null && state.startsWith("40"))
                || ("HY000".equals(state) && e.getErrorCode() == 1205);
    }

    @Override
    @SneakyThrows
    public void close() {
        if (connection != null) {
            connection.close();
        }
    }
}
