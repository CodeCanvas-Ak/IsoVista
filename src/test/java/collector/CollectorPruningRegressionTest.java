package collector;

import checker.C4.C4;
import collector.H2.H2Collector;
import config.Config;
import history.History;
import history.Operation;
import history.Session;
import history.Transaction;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression lock for historical collector fixes (c371166 / a9b355f): failed attempts are rolled
 * back in real H2, pruned from both session and transaction maps, empty sessions are removed, and
 * the register table is dropped on both partial and total failure.
 */
class CollectorPruningRegressionTest {
    private static final String USER = "sa";

    @Test
    void partialRollbacksArePrunedEmptySessionsRemovedAndTableDropped() throws Exception {
        Properties config = testConfig();
        String url = config.getProperty(Config.DB_URL);
        History<Long, Long> history = new History<>();
        addTxn(history, 7L, 71L, 1L, 11L);
        addTxn(history, 7L, 72L, 1L, 12L);
        addTxn(history, 7L, 73L, 2L, 13L);
        addTxn(history, 12L, 121L, 1L, 21L);
        addTxn(history, 40L, 401L, 1L, 41L);

        H2Collector collector = new H2Collector(config);
        try (Connection keeper = DriverManager.getConnection(url, USER, "")) {
            collector.collectRegisters(history, () -> new HookedDbClient(
                    url, config.getProperty(Config.DB_USERNAME), config.getProperty(Config.DB_PASSWORD),
                    collector.registerTable, false));

            assertEquals(Set.of(0L, 7L, 40L), history.getSessions().keySet(),
                    "session 12 (all aborted) must be pruned, sessions 7 and 40 kept with sparse ids, plus init session 0");
            assertEquals(List.of(71L, 73L), sessionTxnIds(history, 7L),
                    "aborted transaction 72 must be removed from its session while neighbours survive");
            assertNull(history.getTransaction(72L));
            assertNull(history.getTransaction(121L));
            assertTrue(history.getTransactions().values().stream().allMatch(Transaction::isSuccess),
                    "returned history must contain only committed transactions");
            assertEquals(0, registerTableCount(keeper), "register table must be dropped after collection");

            // End-to-end bridge to historical c3a41b0: pruned history feeds C4 without TreeClock overflow.
            Properties c4Props = new Properties();
            c4Props.setProperty(Config.CHECKER_ISOLATION, "READ_COMMITTED");
            assertDoesNotThrow(() -> new C4<Long, Long>(c4Props).verify(history));
        } finally {
            collector.close();
        }
    }

    @Test
    void allTransactionsAbortedFailsLoudlyAndStillDropsRegisterTable() throws Exception {
        Properties config = testConfig();
        String url = config.getProperty(Config.DB_URL);
        History<Long, Long> history = new History<>();
        addTxn(history, 5L, 51L, 1L, 11L);
        addTxn(history, 5L, 52L, 1L, 12L);

        H2Collector collector = new H2Collector(config);
        try (Connection keeper = DriverManager.getConnection(url, USER, "")) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> collector.collectRegisters(history, () -> new HookedDbClient(
                            url, config.getProperty(Config.DB_USERNAME), config.getProperty(Config.DB_PASSWORD),
                            collector.registerTable, true)));
            assertTrue(failure.getMessage().contains("without any committed transaction"), failure.getMessage());
            assertEquals(0, registerTableCount(keeper), "register table must be dropped even when every transaction aborts");
        } finally {
            collector.close();
        }
    }

    private static final class HookedDbClient extends DBClient {
        private final boolean failAll;
        private int opAttempts;

        private HookedDbClient(String url, String username, String password, String table, boolean failAll) {
            super(url, username, password, table);
            this.failAll = failAll;
            this.maxRestartTimes = 3;
        }

        private long activeSession = -1L;

        @Override
        void execSession(Session<Long, Long> session, IsolationLevel isolationLevel, Capture capture,
                         SmallBankLedger bank) {
            this.opAttempts = 0;
            this.activeSession = session.getId();
            super.execSession(session, isolationLevel, capture, bank);
        }

        @Override
        protected void afterOperation() {
            int index = opAttempts++;
            boolean abort;
            if (failAll) {
                abort = true;
            } else {
                // For session 12 abort everything; for session 7 abort only the second transaction (ops #1..#3 retries).
                abort = activeSession == 12L || (activeSession == 7L && index >= 1 && index <= 3);
            }
            if (abort) {
                sneakyThrow(new SQLTransactionRollbackException("simulated retryable conflict", "40001"));
            }
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> RuntimeException sneakyThrow(Throwable error) throws E {
            throw (E) error;
        }
    }

    private static void addTxn(History<Long, Long> history, long sessionId, long txnId, long key, long value) {
        Session<Long, Long> session = history.getSession(sessionId) != null
                ? history.getSession(sessionId) : history.addSession(sessionId);
        // Leave success=false: DBClient executes only not-yet-committed transactions.
        Transaction<Long, Long> txn = history.addTransaction(session, txnId);
        history.addOperation(txn, Operation.Type.WRITE, key, value);
    }

    private static List<Long> sessionTxnIds(History<Long, Long> history, long sessionId) {
        return history.getSession(sessionId).getTransactions().stream()
                .map(Transaction::getId)
                .collect(Collectors.toList());
    }

    private static int registerTableCount(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='DBTEST'")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private static Properties testConfig() {
        Properties config = new Properties();
        config.setProperty(Config.DB_URL, "jdbc:h2:mem:collector_prune_" + UUID.randomUUID());
        config.setProperty(Config.DB_USERNAME, USER);
        config.setProperty(Config.DB_PASSWORD, "");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_SERIALIZATION");
        config.setProperty(Config.WORKLOAD_KEY, "2");
        return config;
    }
}
