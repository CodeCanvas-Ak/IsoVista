package collector.postgresql;

import collector.DBClient;

public class PostgreSQLClient extends DBClient {
    public PostgreSQLClient(String url, String username, String password) {
        super(url, username, password);
    }

    PostgreSQLClient(String url, String username, String password, String table) {
        super(url, username, password, table);
    }
}