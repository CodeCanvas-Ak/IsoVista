package collector.maria;

import collector.DBClient;

public class MariaClient extends DBClient {
    public MariaClient(String url, String username, String password) {
        super(url, username, password);
    }

    MariaClient(String url, String username, String password, String table) {
        super(url, username, password, table);
    }
}