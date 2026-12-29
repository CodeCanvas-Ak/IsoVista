import java.sql.DriverManager;
import java.util.Map;

/** Run with only the packaged JAR on the classpath. No connections or credentials. */
class CheckJdbcDrivers {
    public static void main(String[] args) throws Exception {
        var expected = Map.of(
                "jdbc:mysql://localhost/dbtest", "com.mysql.cj.jdbc.Driver",
                "jdbc:postgresql://localhost/dbtest", "org.postgresql.Driver",
                "jdbc:mariadb://localhost/dbtest", "org.mariadb.jdbc.Driver",
                "jdbc:h2:mem:dbtest", "org.h2.Driver");
        for (var entry : expected.entrySet()) {
            var actual = DriverManager.getDriver(entry.getKey()).getClass().getName();
            if (!entry.getValue().equals(actual)) {
                throw new IllegalStateException("Expected " + entry.getValue() + ", found " + actual);
            }
            System.out.println("Discovered " + actual);
        }
    }
}
