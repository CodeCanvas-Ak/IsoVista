package collector.H2;

import collector.DBClient;
import collector.RegisterCollector;

import java.util.Properties;

public class H2Collector extends RegisterCollector {
    public static final String NAME = "H2";

    static {
        loadDriver("org.h2.Driver");
    }

    public H2Collector(Properties config) {
        super(config);
    }

    @Override
    protected DBClient newClient() {
        return new H2Client(url, username, password, registerTable);
    }

    @Override
    protected void createTable() {
        createRegisterTable("SCHEMA", "var BIGINT NOT NULL PRIMARY KEY, val BIGINT NOT NULL");
    }
}