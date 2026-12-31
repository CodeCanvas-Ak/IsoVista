package util;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies classpath packaging boundaries without loading JNI libraries or opening DB connections. */
class PackagedResourcesContractTest {
    private static final List<String> BUSINESS_NATIVE_LIBS = List.of(
            "libminisat_lib_shared_ser.so",
            "libminisat_lib_shared_si.so",
            "libmonosat.so",
            "libsmtchecker-ser.so",
            "libsmtchecker-si.so",
            "libz3.so");

    @Test
    void businessNativeLibrariesStayOutOfClasspathWhileConfigurationAndJnaRemain() throws Exception {
        var loader = PackagedResourcesContractTest.class.getClassLoader();
        for (String name : BUSINESS_NATIVE_LIBS) {
            assertNull(loader.getResource(name), name + " must be supplied on the system library path, not bundled");
        }
        for (String config : List.of("isovista-checkers.json", "logback.xml")) {
            var url = loader.getResource(config);
            assertNotNull(url, config + " must remain packaged");
            assertTrue(Files.isRegularFile(Path.of(url.toURI())) || url.toString().contains("!"),
                    config + " must resolve to a file or jar entry");
        }
        assertNotNull(loader.getResource("com/sun/jna/linux-x86-64/libjnidispatch.so"),
                "JNA Linux platform library must remain packaged");
        assertNotNull(loader.getResource("com/sun/jna/darwin-aarch64/libjnidispatch.jnilib"),
                "JNA macOS platform library must remain packaged");
    }

    @Test
    void jdbcDriversAreDiscoveredThroughPackagedServiceDescriptors() throws Exception {
        assertNotNull(PackagedResourcesContractTest.class.getClassLoader()
                .getResource("META-INF/services/java.sql.Driver"));
        Map<String, String> expected = Map.of(
                "jdbc:mysql://localhost/dbtest", "com.mysql.cj.jdbc.Driver",
                "jdbc:postgresql://localhost/dbtest", "org.postgresql.Driver",
                "jdbc:mariadb://localhost/dbtest", "org.mariadb.jdbc.Driver",
                "jdbc:h2:mem:dbtest", "org.h2.Driver");
        for (var entry : expected.entrySet()) {
            assertEquals(entry.getValue(), DriverManager.getDriver(entry.getKey()).getClass().getName());
        }
    }
}
