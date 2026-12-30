package checker.PolySI.verifier;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PolySILoggingTest {
    @TempDir
    Path tempDir;

    private static ch.qos.logback.classic.Logger loggerOf(Class<?> cls) {
        return (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(cls);
    }

    @Test
    void internalConsistencyDiagnosticsGoThroughSlf4jInsteadOfStderr() throws Exception {
        Path file = tempDir.resolve("bad-read.txt");
        Files.writeString(file, "w(1,1,1,1)\nr(1,99,2,2)\n");
        History<Long, Long> history = new TextHistoryLoader().loadHistory(file.toString());

        var log = loggerOf(Utils.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        log.addAppender(appender);

        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(capturedErr));
        try {
            assertNotNull(Utils.verifyInternalConsistency(history));
        } finally {
            System.setErr(originalErr);
            log.detachAppender(appender);
            appender.stop();
        }

        assertEquals("", capturedErr.toString(), "PolySI diagnostics must not write directly to System.err");
        assertTrue(appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains("has no corresponding write")),
                "expected SLF4J diagnostic log captured in output.log logging pipeline");
    }
}
