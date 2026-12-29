package collector;

import config.Config;
import history.History;
import generator.smallbank.SmallBankPlan;
import lombok.SneakyThrows;
import util.SessionTasks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Set;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public abstract class Collector<KeyType, ValType> {
    private Capture capture;
    private Path pendingDrop;
    private SmallBankPlan bank;

    public void setBank(SmallBankPlan plan) {
        this.bank = plan;
    }

    public void setCapture(Capture capture) {
        this.capture = capture;
    }

    protected String url;
    protected String username;
    protected String password;
    protected Connection connection;
    protected long nKey;
    protected IsolationLevel isolation;
    protected final String registerTable = "dbtest.variables_" + UUID.randomUUID().toString().replace("-", "");

    @SneakyThrows
    public Collector(Properties config) {
        this.url = config.getProperty(Config.DB_URL);
        this.username = config.getProperty(Config.DB_USERNAME);
        this.password = config.getProperty(Config.DB_PASSWORD);
        this.nKey = Long.parseLong(config.getProperty(Config.WORKLOAD_KEY));
        this.isolation = IsolationLevel.valueOf(config.getProperty(Config.DB_ISOLATION));
        this.connection = DriverManager.getConnection(url, username, password);
    }

    public abstract History<KeyType, ValType> collect(History<KeyType, ValType> history);

    protected abstract void createTable();

    protected abstract void createVariables(long nKey);

    protected abstract void dropDatabase();

    @SneakyThrows
    protected final History<Long, Long> collectRegisters(History<Long, Long> history,
                                                        Supplier<? extends DBClient> clients) {
        var ledger = bank == null ? null : new SmallBankLedger(bank);
        if (bank == null) {
            createTable();
        } else {
            if (capture == null || nKey != bank.keys()) throw new IllegalArgumentException("Invalid bank capture");
            createRegisterTable("SCHEMA", "var BIGINT PRIMARY KEY, val BIGINT NOT NULL, cents BIGINT NOT NULL DEFAULT "
                    + bank.initialCents());
        }
        Set<DBClient> activeClients = ConcurrentHashMap.newKeySet();
        Runtime runtime = Runtime.getRuntime();
        var cleanupDone = new CompletableFuture<Void>();
        Thread shutdown = new Thread(() -> {
            try {
                cleanUpOnShutdown(activeClients);
            } finally {
                cleanupDone.complete(null);
            }
        }, "cleanup-register-table");
        runtime.addShutdownHook(shutdown);
        try (AutoCloseable table = () -> {
            try {
                runtime.removeShutdownHook(shutdown);
            } catch (IllegalStateException stopping) {
                // Main closes the DDL connection as soon as collect returns. The hook
                // may still need it, even if its thread hasn't started running yet.
                cleanupDone.join();
                return;
            }
            dropDatabase();
        }) {
            createVariables(nKey);
            var tasks = new ArrayList<Callable<Void>>();
            for (var session : history.getSessions().values()) {
                tasks.add(() -> {
                    try (var client = clients.get()) {
                        activeClients.add(client);
                        try {
                            client.execSession(session, isolation, capture, ledger);
                        } finally {
                            activeClients.remove(client);
                        }
                    } catch (Exception failure) {
                        if (capture != null) capture.cancel();
                        throw failure;
                    }
                    return null;
                });
            }
            SessionTasks.run(tasks);
            if (ledger != null) ledger.reconcile(connection, registerTable, history, capture);
        }

        int attempted = history.getTransactions().size();
        history.getSessions().values().forEach(session -> session.getTransactions().removeIf(txn -> !txn.isSuccess()));
        history.getSessions().entrySet().removeIf(entry -> entry.getValue().getTransactions().isEmpty());
        history.getTransactions().entrySet().removeIf(entry -> !entry.getValue().isSuccess());
        if (attempted > 0 && history.getTransactions().isEmpty()) {
            throw new IllegalStateException("Collection completed without any committed transaction");
        }
        history.addInitSession();
        return history;
    }

    private void cleanUpOnShutdown(Set<DBClient> clients) {
        for (var client : clients) {
            try {
                client.close();
            } catch (Exception e) {
                System.err.println("Cannot close a JDBC session during collection shutdown: " + e.getClass().getSimpleName());
            }
        }
        try {
            dropDatabase();
        } catch (Exception e) {
            System.err.println("Cannot remove collector table " + registerTable + ": " + e.getClass().getSimpleName());
        }
    }

    @SneakyThrows
    protected final void initializeRegisterRows(long keys) {
        try (var insert = connection.prepareStatement("INSERT INTO " + registerTable + " (var, val) VALUES (?, 0)")) {
            for (long key = 1; key <= keys; key++) {
                insert.setLong(1, key);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    @SneakyThrows
    protected final void createRegisterTable(String schemaType, String columns) {
        try (var statement = connection.createStatement()) {
            try {
                statement.executeUpdate("CREATE " + schemaType + " IF NOT EXISTS dbtest");
            } catch (SQLException e) {
                // PostgreSQL can race on the catalog when the first two runs create the schema.
                String state = e.getSQLState();
                if (!"42P06".equals(state) && !"23505".equals(state)) {
                    throw e;
                }
                try (var schemas = connection.getMetaData().getSchemas(null, "dbtest")) {
                    if (!schemas.next()) throw e;
                }
            }
            // The worker owns a unique working directory. Record intent before DDL:
            // after a hard kill, only the operator can verify whether this table exists.
            if ("1".equals(System.getenv("ISOVISTA_TRACK_REGISTER"))) {
                pendingDrop = Files.createFile(Path.of(registerTable + ".pending"));
            }
            statement.executeUpdate("CREATE TABLE " + registerTable + " (" + columns + ")");
        }
    }

    @SneakyThrows
    protected final void dropRegisterTable() {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate("DROP TABLE " + registerTable);
            if (pendingDrop != null) Files.deleteIfExists(pendingDrop);
        }
    }

    @SneakyThrows
    public void close() {
        if (connection != null) {
            connection.close();
        }
    }
}
