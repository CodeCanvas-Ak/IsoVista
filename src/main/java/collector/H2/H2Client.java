package collector.H2;

import collector.DBClient;

public class H2Client extends DBClient {
    public H2Client(String url, String username, String password) {
        super(url, username, password);
    }

    H2Client(String url, String username, String password, String table) {
        super(url, username, password, table);
    }
}