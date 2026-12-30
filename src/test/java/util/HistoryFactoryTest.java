package util;

import history.loader.ElleHistoryLoader;
import history.loader.TextHistoryLoader;
import history.serializer.ElleHistorySerializer;
import history.serializer.TextHistorySerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HistoryFactoryTest {
    @Test
    void loaderAndSerializerIgnoreCaseAndReportInvalidValuesConsistently() {
        assertInstanceOf(TextHistoryLoader.class, HistoryLoaderFactory.getHistoryLoader("TEXT"));
        assertInstanceOf(ElleHistoryLoader.class, HistoryLoaderFactory.getHistoryLoader("ELLE"));
        assertInstanceOf(TextHistorySerializer.class, HistorySerializerFactory.getHistorySerializer("TEXT"));
        assertInstanceOf(ElleHistorySerializer.class, HistorySerializerFactory.getHistorySerializer("ELLE"));

        var loaderError = assertThrows(IllegalArgumentException.class, () -> HistoryLoaderFactory.getHistoryLoader("csv"));
        assertTrue(loaderError.getMessage().contains("csv"));
        var loaderNull = assertThrows(IllegalArgumentException.class, () -> HistoryLoaderFactory.getHistoryLoader(null));
        assertTrue(loaderNull.getMessage().contains("null"));
        var serializerError = assertThrows(IllegalArgumentException.class, () -> HistorySerializerFactory.getHistorySerializer("csv"));
        assertTrue(serializerError.getMessage().contains("csv"));
        assertThrows(IllegalArgumentException.class, () -> HistorySerializerFactory.getHistorySerializer(null));
    }
}
