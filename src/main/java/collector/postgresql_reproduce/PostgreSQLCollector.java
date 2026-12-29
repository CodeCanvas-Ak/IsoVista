package collector.postgresql_reproduce;

import collector.DBClient;
import collector.RegisterCollector;

import java.util.Properties;

public class PostgreSQLCollector extends RegisterCollector {
    public static final String NAME = "POSTGRES";

    static {
        loadDriver("org.postgresql.Driver");
    }

    public PostgreSQLCollector(Properties config) {
        super(config);
    }

    @Override
    protected DBClient newClient() {
        return new PostgreSQLClient(url, username, password, registerTable);
    }

    @Override
    protected void createTable() {
        createRegisterTable("SCHEMA", "var INT PRIMARY KEY, val INT");
    }

    @Override
    protected void createVariables(long nKey) {
        // This workload uses upserts instead of pre-populated registers.
    }
}