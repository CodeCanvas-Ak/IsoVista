package collector.maria;

import collector.DBClient;
import collector.RegisterCollector;

import java.util.Properties;

public class MariaCollector extends RegisterCollector {
    public static final String NAME = "MARIA";

    static {
        loadDriver("org.mariadb.jdbc.Driver");
    }

    public MariaCollector(Properties config) {
        super(config);
    }

    @Override
    protected DBClient newClient() {
        return new MariaClient(url, username, password, registerTable);
    }

    @Override
    protected void createTable() {
        createRegisterTable("DATABASE", "var BIGINT(64) UNSIGNED NOT NULL PRIMARY KEY, val BIGINT(64) UNSIGNED NOT NULL");
    }
}