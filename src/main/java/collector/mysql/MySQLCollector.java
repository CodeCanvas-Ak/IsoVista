package collector.mysql;

import collector.DBClient;
import collector.RegisterCollector;

import java.util.Properties;

public class MySQLCollector extends RegisterCollector {
    public static final String NAME = "MYSQL";

    static {
        loadDriver("com.mysql.cj.jdbc.Driver");
    }

    public MySQLCollector(Properties config) {
        super(config);
    }

    @Override
    protected DBClient newClient() {
        return new MySQLClient(url, username, password, registerTable);
    }

    @Override
    protected void createTable() {
        createRegisterTable("DATABASE", "var BIGINT(64) UNSIGNED NOT NULL PRIMARY KEY, val BIGINT(64) UNSIGNED NOT NULL");
    }
}