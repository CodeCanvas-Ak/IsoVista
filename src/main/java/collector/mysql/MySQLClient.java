package collector.mysql;

import collector.DBClient;

public class MySQLClient extends DBClient {
    public MySQLClient(String url, String username, String password) {
        super(url, username, password);
    }

    MySQLClient(String url, String username, String password, String table) {
        super(url, username, password, table);
    }
}