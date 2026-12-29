import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Isolated JDBC control. A timed-out delete must never enter the committed scan history. */
class ScanConflict {
    private static void require(boolean condition, String reason) throws SQLException {
        if (!condition) throw new SQLException(reason);
    }

    private static int read(Connection db, String table) throws SQLException {
        try (var stmt = db.createStatement();
             var rs = stmt.executeQuery("SELECT field0 FROM " + table + " WHERE ycsb_key = 'user20'")) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private static Map<String, Object> run(boolean pg, int isolation) throws Exception {
        Class.forName(pg ? "org.postgresql.Driver" : "org.h2.Driver");
        String url = pg ? "jdbc:postgresql://127.0.0.1:5432/postgres" : "jdbc:h2:mem:control";
        String user = pg ? "postgres" : "sa";
        String table = "dbtest.conflict_" + UUID.randomUUID().toString().replace("-", "");
        var evidence = new LinkedHashMap<String, Object>();
        try (var setup = DriverManager.getConnection(url, user, "");
             var ddl = setup.createStatement();
             var b = DriverManager.getConnection(url, user, "");
             var c = DriverManager.getConnection(url, user, "")) {
            evidence.put("database", setup.getMetaData().getDatabaseProductName());
            evidence.put("version", setup.getMetaData().getDatabaseProductVersion());
            evidence.put("jdbc_isolation", isolation);
            for (var session : new Connection[]{b, c}) {
                session.setTransactionIsolation(isolation);
                require(session.getTransactionIsolation() == isolation, "Isolation mismatch");
            }
            ddl.execute("CREATE SCHEMA IF NOT EXISTS dbtest");
            ddl.execute("CREATE TABLE " + table + " (ycsb_key VARCHAR(24) PRIMARY KEY, field0 INT NOT NULL)");
            try (var update = b.createStatement(); var delete = c.createStatement()) {
                ddl.executeUpdate("INSERT INTO " + table + " VALUES ('user20', 20)");
                delete.execute(pg ? "SET lock_timeout = '300ms'" : "SET LOCK_TIMEOUT 300");
                delete.setQueryTimeout(10);
                b.setAutoCommit(false);
                c.setAutoCommit(false);
                require(update.executeUpdate("UPDATE " + table + " SET field0=25 WHERE ycsb_key='user20'") == 1,
                        "Update missed its row");
                long start = System.nanoTime();
                try {
                    delete.executeUpdate("DELETE FROM " + table + " WHERE ycsb_key='user20' AND field0=20");
                    throw new IllegalStateException("Same-key delete returned before the update committed");
                } catch (SQLException failure) {
                    evidence.put("wait_ms", (System.nanoTime() - start) / 1_000_000);
                    evidence.put("sql_state", failure.getSQLState());
                    evidence.put("vendor_code", failure.getErrorCode());
                    if (pg ? !"55P03".equals(failure.getSQLState()) : failure.getErrorCode() != 50200) throw failure;
                    c.rollback();
                    evidence.put("first_delete", "rolled_back");
                }
                b.commit();
                evidence.put("update", "committed");
                int current = read(c, table);
                evidence.put("retry_read", current);
                require(current == 25, "Retry did not see committed update");
                int stale = delete.executeUpdate("DELETE FROM " + table + " WHERE ycsb_key='user20' AND field0=20");
                evidence.put("stale_delete_rows", stale);
                require(stale == 0, "Stale predicate removed the updated version");
                require(delete.executeUpdate("DELETE FROM " + table + " WHERE ycsb_key='user20' AND field0=25") == 1,
                        "Fresh predicate missed the updated version");
                c.commit();
                evidence.put("fresh_delete", "committed");
                require(read(setup, table) == -1, "Delete not visible to observer");
                evidence.put("final_absent", true);
            } finally {
                if (!b.getAutoCommit()) b.rollback();
                if (!c.getAutoCommit()) c.rollback();
                ddl.execute("DROP TABLE " + table);
            }
        }
        return evidence;
    }

    public static void main(String[] args) throws Exception {
        var mapper = new ObjectMapper();
        for (int isolation : new int[]{Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ}) {
            System.out.println(mapper.writeValueAsString(run("postgres".equals(args[0]), isolation)));
        }
    }
}
