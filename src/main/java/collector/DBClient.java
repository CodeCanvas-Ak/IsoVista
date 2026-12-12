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

    public void execSession(Session<Long, Long> session, IsolationLevel isolationLevel) {
        execSession(session, isolationLevel, null);
    }

    @SneakyThrows
    void execSession(Session<Long, Long> session, IsolationLevel isolationLevel, Capture capture) {
        connection.setAutoCommit(false);
        connection.setTransactionIsolation(isolationLevel.getConstant());
        if (capture != null) capture.session(session.getId(), connection, maxRestartTimes);

        try (var read = connection.prepareStatement("SELECT val FROM " + table + " WHERE var=?");
             var write = connection.prepareStatement(writeSql())) {
            for (var transaction : session.getTransactions()) {
                for (int attempt = 0; !transaction.isSuccess() && attempt < maxRestartTimes; attempt++) {
                    for (var op : transaction.getOps()) {
                        if (op.getType() == Operation.Type.READ) op.setValue(null);
                    }
                    boolean committing = false;
                    long started = capture == null ? 0 : capture.now();
                    if (capture != null) capture.begin(transaction, attempt);
                    try {
                        for (var op : transaction.getOps()) {
                            if (capture != null) capture.before(transaction, attempt, op);
                            long start = capture == null ? 0 : capture.now();
                            int affected;
                            if (op.getType() == Operation.Type.WRITE) {
                                bindWrite(write, op);
                                affected = write.executeUpdate();
                                if (affected != 1) throw new SQLException("Unexpected register update count");
                            } else {
                                read.setLong(1, op.getKey());
                                try (var rows = read.executeQuery()) {
                                    affected = rows.next() ? 1 : 0;
                                    op.setValue(affected == 1 ? rows.getLong(1) : missingValue(op.getKey()));
                                    if (affected == 1 && rows.wasNull()) throw new SQLException("Null register value");
                                }
                            }
                            if (capture != null) capture.operation(transaction, attempt, op, start, affected);
                            afterOperation();
                        }
                        if (capture != null) capture.boundary(transaction, attempt, "commit_request");
                        committing = true;
                        connection.commit();
                    } catch (SQLException | InterruptedException | RuntimeException e) {
                        boolean retryable = e instanceof SQLException && canRetry((SQLException) e, committing);
                        boolean unknown = committing && !retryable;
                        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                        long rollbackStart = capture == null ? 0 : capture.now();
                        try {
                            connection.rollback();
                        } catch (SQLException rollbackFailure) {
                            e.addSuppressed(rollbackFailure);
                            if (capture != null) capture.finish(transaction, attempt, started,
                                    unknown ? "commit_unknown" : "rollback_failed", e);
                            throw e;
                        }
                        if (capture != null) {
                            capture.rollback(transaction, attempt, rollbackStart);
                            capture.finish(transaction, attempt, started, unknown ? "commit_unknown" : "aborted", e);
                        }
                        if (!retryable) throw e;
                        continue;
                    }
                    // A trace write failure after commit must never trigger a second execution.
                    transaction.setSuccess(true);
                    if (capture != null) capture.finish(transaction, attempt, started, "committed", null);
                    log.trace("transaction {} success", transaction.getId());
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

    private static boolean canRetry(SQLException e, boolean committing) {
        String state = e.getSQLState();
        return e instanceof SQLTransactionRollbackException || (state != null && state.startsWith("40"))
                || (!committing && "HY000".equals(state) && e.getErrorCode() == 1205);
    }

    @Override
    @SneakyThrows
    public void close() {
        if (connection != null) {
            connection.close();
        }
    }
}
