package config;

import java.util.Properties;
import java.util.regex.Pattern;

/** Produces redacted configuration snapshots safe for archived artifacts. */
public final class ConfigSanitizer {
    private static final String REDACTED = "<redacted>";
    private static final Pattern URL_CREDENTIAL_PARAMETER = Pattern.compile(
            "(?i)([?;&](?:password|pwd|pass|token|access_token|secret)=)([^&#;]*)");
    private static final Pattern URL_USER_INFO_PASSWORD = Pattern.compile("(?i)(//[^/\\s:@]+:)[^@/\\s]+@");

    private ConfigSanitizer() {
    }

    public static Properties withoutSecrets(Properties config) {
        Properties archivedConfig = new Properties();
        archivedConfig.putAll(config);
        archivedConfig.remove(Config.DB_PASSWORD);
        String databaseUrl = archivedConfig.getProperty(Config.DB_URL);
        if (databaseUrl != null) {
            archivedConfig.setProperty(Config.DB_URL, sanitizeDatabaseUrl(databaseUrl));
        }
        return archivedConfig;
    }

    private static String sanitizeDatabaseUrl(String databaseUrl) {
        String sanitized = URL_CREDENTIAL_PARAMETER.matcher(databaseUrl).replaceAll("$1" + REDACTED);
        return URL_USER_INFO_PASSWORD.matcher(sanitized).replaceAll("$1" + REDACTED + "@");
    }
}
