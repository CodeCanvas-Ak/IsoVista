package checker.PolySI;

import history.AuctionHistory;
import history.History;
import history.Operation;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.List;

/** Item version and the one fresh bid's presence are distinct, atomically written registers. */
final class AuctionProjection {
    private AuctionProjection() {}

    static String limitation(AuctionHistory h) {
        var before = h.history(false);
        if (!h.first().items.get(0).equals(h.initialItem())
                || (h.input().joined() && !h.first().bids.equals(before))) return "Unknown pre-StoreBid read";
        if (!h.second().bids.equals(before) && !h.second().bids.equals(h.history(true))) {
            return "Cannot infer fresh bid presence from an unexplained history";
        }
        if (h.input().joined()) {
            var item = h.second().items.get(0);
            if (!item.equals(h.initialItem()) && !item.equals(h.finalItem())) return "Unknown auction summary";
        }
        return null;
    }

    static History<Long, Long> registers(AuctionHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        var writer = result.addTransaction(result.addSession(2), 2);
        long readKey = 2L * h.input().getReadItem();
        long writeKey = 2L * h.input().getBid().getItem();
        for (long key = 2; key <= 6; key += 2) {
            result.addOperation(initial, Operation.Type.WRITE, key, 0L);
            result.addOperation(initial, Operation.Type.WRITE, key + 1, 0L);
        }
        // Odd keys describe the bid list of their own item. An unrelated insert never changes it.
        for (var e : List.of(h.first(), h.second())) {
            if (e.items != null) result.addOperation(reader, Operation.Type.READ, readKey,
                    e.items.get(0).equals(h.initialItem()) ? 0L : 1L);
            if (e.bids != null) result.addOperation(reader, Operation.Type.READ, readKey + 1,
                    e.bids.equals(h.history(false)) ? 0L : 1L);
        }
        result.addOperation(writer, Operation.Type.READ, writeKey, 0L);
        result.addOperation(writer, Operation.Type.WRITE, writeKey + 1, 1L);
        result.addOperation(writer, Operation.Type.WRITE, writeKey, 1L);
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("auction_versions.txt").toString());
        }
        return result;
    }
}
