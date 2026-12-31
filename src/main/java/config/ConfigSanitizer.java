package config;

import java.util.Locale;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Single secret-filtering rule set shared by archived config snapshots, log/error text
 * and isolated worker config filtering. Secret-bearing keys are dropped from maps, and
 * credentials embedded in URLs or key=value parameters are redacted or rejected.
 */
public final class ConfigSanitizer {
    private static final String REDACTED = "<redacted>";
    private static final String[] SECRET_KEY_MARKERS = {
            "password", "passwd", "pwd", "secret", "token", "credential"
    };
    private static final Pattern URL_CREDENTIAL_PARAMETER = Pattern.compile(
            "(?i)([?;&](?:password|pwd|pass|token|access_token|secret)=)([^&#;]*)");
    private static final Pattern URL_USER_INFO_PASSWORD = Pattern.compile("(?i)(//[^/\\s:@]+:)[^@/\\s]+@");
    private static final Pattern EMBEDDED_SECRET_PARAMETER = Pattern.compile(
            "(?i)(?:^|[?;&\\s])(?:password|passwd|pwd|pass|token|access_token|secret)=[^&;\\s]+");

    private ConfigSanitizer() {
    }

    /** Case-insensitive key-name check against the shared secret marker set. */
    public static boolean isSecretKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        for (String marker : SECRET_KEY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** True when a value string embeds URL user-info passwords or credential key=value parameters. */
    public static boolean hasUrlCredentials(String value) {
        if (value == null) {
            return false;
        }
        return URL_USER_INFO_PASSWORD.matcher(value).find()
                || URL_CREDENTIAL_PARAMETER.matcher(value).find()
                || EMBEDDED_SECRET_PARAMETER.matcher(value).find();
    }

    /** Redacts URL user-info passwords and URL query/semicolon credential parameters in arbitrary text. */
    public static String redactCredentials(String text) {
        if (text == null) {
            return null;
        }
        String sanitized = URL_CREDENTIAL_PARAMETER.matcher(text).replaceAll("$1" + REDACTED);
        return URL_USER_INFO_PASSWORD.matcher(sanitized).replaceAll("$1" + REDACTED + "@");
    }

    /** Returns a fresh archive-safe copy: secret keys removed and embedded URL credentials redacted. */
    public static Properties withoutSecrets(Properties config) {
        Properties archivedConfig = new Properties();
        if (config == null) {
            return archivedConfig;
        }
        for (String key : config.stringPropertyNames()) {
            if (isSecretKey(key)) {
                continue;
            }
            String value = config.getProperty(key);
            if (value != null) {
                archivedConfig.setProperty(key, redactCredentials(value));
            }
        }
        return archivedConfig;
    }
}
