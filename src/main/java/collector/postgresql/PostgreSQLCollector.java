package collector.postgresql;

import collector.DBClient;
import collector.RegisterCollector;

import java.util.Properties;

public class PostgreSQLCollector extends RegisterCollector {
    public static final String NAME = "POSTGRES-SAVE";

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
        createRegisterTable("SCHEMA", "var BIGINT PRIMARY KEY, val BIGINT NOT NULL");
    }
}