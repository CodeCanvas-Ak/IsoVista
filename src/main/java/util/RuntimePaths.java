package util;

import java.nio.file.Path;

/** Resolves packaged assets when a verification has a separate working directory. */
public final class RuntimePaths {
    private RuntimePaths() {
    }

    public static Path resolve(String relativePath) {
        String root = System.getenv("ISOVISTA_ROOT");
        Path base = root == null || root.isBlank() ? Path.of("") : Path.of(root);
        return base.resolve(relativePath).toAbsolutePath().normalize();
    }
}
