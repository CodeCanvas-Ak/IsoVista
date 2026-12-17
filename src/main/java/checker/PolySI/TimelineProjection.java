package checker.PolySI;

import history.History;
import history.Operation;
import history.TimelineHistory;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;

import static history.TimelineHistory.FOLLOWING;
import static history.TimelineHistory.TWEETS;
import static history.TimelineHistory.visible;

/** Key 1 denotes the viewer’s following set. Keys 2..5 denote each author's complete tweet list. */
final class TimelineProjection {
    private TimelineProjection() {}

    static String limitation(TimelineHistory h) {
        var p = h.input();
        if (!FOLLOWING.equals(h.first().following) || (p.joined() && !h.before().equals(h.first().tweets))) {
            return "Unknown pre-commit timeline read";
        }
        var ids = h.secondAuthors();
        if (!ids.equals(FOLLOWING) && !ids.equals(h.writer().following)) return "Unknown following set";
        var seen = h.second().tweets;
        if (!seen.equals(visible(ids, TWEETS))) {
            if (!seen.equals(visible(ids, h.writer().tweets))) return "Unknown tweet source, content or order";
            // The trace pins A's first statement before B. A pure version graph cannot order
            // them if A only read membership and the writer only appended a tweet.
            if (!p.joined() && !p.changesEdge()) return "Split post needs the observed schedule to order A before B";
        }
        return null;
    }

    static History<Long, Long> registers(TimelineHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        var writer = result.addTransaction(result.addSession(2), 2);
        var p = h.input();
        for (long key = 1; key <= 5; key++) result.addOperation(initial, Operation.Type.WRITE, key, 0L);
        result.addOperation(reader, Operation.Type.READ, 1L, 0L);
        if (p.joined()) {
            for (long id : FOLLOWING) result.addOperation(reader, Operation.Type.READ, id, 0L);
            result.addOperation(reader, Operation.Type.READ, 1L, h.second().following.equals(FOLLOWING) ? 0L : 1L);
        }
        boolean fresh = !h.second().tweets.equals(visible(h.secondAuthors(), TWEETS));
        for (long id : h.secondAuthors()) {
            result.addOperation(reader, Operation.Type.READ, id, fresh && id == p.getAuthor() ? 1L : 0L);
        }
        if (p.changesEdge()) result.addOperation(writer, Operation.Type.WRITE, 1L, 1L);
        if (p.posts()) result.addOperation(writer, Operation.Type.WRITE, (long) p.getAuthor(), 1L);
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("timeline_versions.txt").toString());
        }
        return result;
    }
}
