package util;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Properties;

/**
 * Code identity written into every run manifest, so an artifact can be traced back to the
 * revision that produced it. The revision comes solely from build-time data packaged in the
 * JAR ({@code build-info.properties}, with packaged git HEAD/ref metadata as local-build
 * fallback): runtime environment variables and process working directory are never consulted.
 */
public final class BuildInfo {

    private static final String UNKNOWN = "unknown";
    private static final String REVISION = loadRevision();
    private static final String VERSION = detectVersion();
    private static final String JAR_SHA256 = hashCurrentJar();

    private BuildInfo() {
    }

    public static String revision() {
        return REVISION;
    }

    public static String version() {
        return VERSION;
    }

    /** SHA-256 of the running JAR file measured at runtime, or null when not launched from a JAR file. */
    public static String jarSha256() {
        return JAR_SHA256;
    }

    private static String loadRevision() {
        Properties properties = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("/build-info.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
            // fall through to packaged git metadata
        }
        String configured = properties.getProperty("commit");
        if (configured != null && !configured.contains("${") && isHexSha(configured.trim())) {
            return configured.trim().toLowerCase(Locale.ROOT);
        }
        return resolvePackagedGitHead();
    }

    private static String resolvePackagedGitHead() {
        String head = readResourceFirstLine("/git-build/HEAD");
        if (head == null) {
            return UNKNOWN;
        }
        if (isHexSha(head)) {
            return head.toLowerCase(Locale.ROOT);
        }
        if (!head.startsWith("ref:")) {
            return UNKNOWN;
        }
        String refName = head.substring(4).trim();
        String loose = readResourceFirstLine("/git-build/" + refName);
        if (loose != null && isHexSha(loose)) {
            return loose.toLowerCase(Locale.ROOT);
        }
        try (InputStream in = BuildInfo.class.getResourceAsStream("/git-build/packed-refs")) {
            if (in != null) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("^")) {
                        continue;
                    }
                    String[] parts = trimmed.split("\\s+");
                    if (parts.length >= 2 && parts[1].equals(refName) && isHexSha(parts[0])) {
                        return parts[0].toLowerCase(Locale.ROOT);
                    }
                }
            }
        } catch (IOException ignored) {
            // packaged-refs optional when loose ref is absent
        }
        return UNKNOWN;
    }

    private static String readResourceFirstLine(String resource) {
        try (InputStream in = BuildInfo.class.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return null;
            }
            int end = content.indexOf('\n');
            return (end >= 0 ? content.substring(0, end) : content).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isHexSha(String value) {
        return value != null && value.matches("[0-9a-fA-F]{7,40}");
    }

    private static String hashCurrentJar() {
        try {
            var codeSource = BuildInfo.class.getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            Path location = Paths.get(codeSource.getLocation().toURI());
            if (!Files.isRegularFile(location)) {
                return null;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(location)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest()) {
                hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return hex.toString();
        } catch (URISyntaxException | IOException | NoSuchAlgorithmException | SecurityException e) {
            return null;
        }
    }

    private static String detectVersion() {
        String version = BuildInfo.class.getPackage().getImplementationVersion();
        if (version != null && !version.isBlank()) {
            return version;
        }
        try (InputStream in = BuildInfo.class.getResourceAsStream("/META-INF/maven/org.example/DBTest/pom.properties")) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                String pomVersion = properties.getProperty("version");
                if (pomVersion != null && !pomVersion.isBlank()) {
                    return pomVersion;
                }
            }
        } catch (IOException ignored) {
            // the manifest is optional
        }
        return "unknown";
    }
}
