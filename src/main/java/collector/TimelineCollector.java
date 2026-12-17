package collector;

import generator.twitter.TimelinePlan;
import history.TimelineHistory;
import history.TimelineHistory.Event;
import history.TimelineHistory.Tweet;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

/** A fixed viewer, an observed author list and a single atomic graph/feed change. */
public final class TimelineCollector extends PredicateCollector<TimelinePlan, Event> {
    private final String prefix = "dbtest.tw_" + UUID.randomUUID().toString().replace("-", "");
    private final String follows = prefix + "_follows", tweets = prefix + "_tweets";
    private final String authors = "SELECT f2 FROM " + follows + " WHERE f1=1 ORDER BY f2 LIMIT 20";
    private final String allTweets = "SELECT id,uid,body FROM " + tweets;
    private final String joined = "SELECT f.f2,t.id,t.uid,t.body FROM " + follows + " f LEFT JOIN " + tweets
            + " t ON t.uid=f.f2 WHERE f.f1=1 ORDER BY t.id DESC NULLS LAST,f.f2";
    private final String follow = "INSERT INTO " + follows + " (f1,f2) VALUES (1,?)";
    private final String unfollow = "DELETE FROM " + follows + " WHERE f1=1 AND f2=?";
    private final String post = "INSERT INTO " + tweets + " (id,uid,body) VALUES (?,?,?)";
    private List<Integer> bound;

    public TimelineCollector() {
        super(new TimelineHistory(), TimelineHistory.FORMAT);
        summary.put("following_sql", authors);
        summary.put("joined_sql", joined);
        summary.put("follow_sql", follow);
        summary.put("unfollow_sql", unfollow);
        summary.put("post_sql", post);
    }

    private List<Integer> following(Connection db) throws SQLException {
        var rows = new ArrayList<Integer>();
        try (var q = prepareSql(db, authors); var r = q.executeQuery()) {
            while (r.next()) rows.add(r.getInt(1));
        }
        return rows;
    }

    private List<Tweet> tweets(Connection db, List<Integer> ids) throws SQLException {
        String sql = allTweets;
        if (ids != null) {
            if (ids.isEmpty()) return List.of();
            sql += " WHERE uid IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
        }
        sql += " ORDER BY id DESC";
        if (ids != null) summary.put("bound_tweets_sql", sql);
        var rows = new ArrayList<Tweet>();
        try (var q = prepareSql(db, sql, ids == null ? new Object[0] : ids.toArray()); var r = q.executeQuery()) {
            while (r.next()) rows.add(new Tweet(r.getInt(1), r.getInt(2), r.getString(3)));
        }
        return rows;
    }

    @Override
    protected Event initialize(Connection setup, TimelinePlan plan, Tables tables) throws SQLException {
        tables.create(follows, "f1 INT NOT NULL, f2 INT NOT NULL, PRIMARY KEY(f1,f2)");
        tables.create(tweets, "id INT PRIMARY KEY, uid INT NOT NULL, body VARCHAR(140) NOT NULL");
        for (int id : TimelineHistory.FOLLOWING) changeOne(setup, follow, id);
        for (var t : TimelineHistory.TWEETS) changeOne(setup, post, t.getId(), t.getAuthor(), t.getBody());
        var initial = Event.observed("initial", plan.input(), following(setup), tweets(setup, null));
        if (!TimelineHistory.FOLLOWING.equals(initial.following) || !TimelineHistory.TWEETS.equals(initial.tweets)) {
            throw new SQLException("Unexpected Twitter preload");
        }
        return initial;
    }

    @Override
    protected Event read(Connection reader, TimelinePlan plan, String name) throws SQLException {
        var p = plan.input();
        if (!p.joined()) {
            if ("a_read_1".equals(name)) {
                bound = List.copyOf(following(reader));
                return Event.observed(name, p, bound, null);
            }
            var e = Event.observed(name, p, null, tweets(reader, bound));
            e.bound = bound;
            return e;
        }
        var ids = new TreeSet<Integer>();
        var rows = new ArrayList<Tweet>();
        try (var q = prepareSql(reader, joined); var r = q.executeQuery()) {
            while (r.next()) {
                ids.add(r.getInt(1));
                int id = r.getInt(2);
                if (!r.wasNull()) rows.add(new Tweet(id, r.getInt(3), r.getString(4)));
            }
        }
        return Event.observed(name, p, List.copyOf(ids), rows);
    }

    @Override
    protected Event write(Connection writer, TimelinePlan plan) throws SQLException {
        var p = plan.input();
        int edges = p.changesEdge() ? changeOne(writer, p.follows() ? follow : unfollow, p.getAuthor()) : 0;
        int posts = p.posts() ? changeOne(writer, post, 105, p.getAuthor(), "new") : 0;
        var event = Event.observed("b_change", p, following(writer), tweets(writer, null));
        event.edgeChanges = edges;
        event.posts = posts;
        return event;
    }

    @Override
    protected void auditFinal(Connection setup, TimelinePlan plan) throws SQLException {
        var ids = following(setup);
        var rows = tweets(setup, null);
        if (!plan.input().finalFollowing().equals(ids) || !plan.input().finalTweets().equals(rows)) {
            throw new SQLException("Committed timeline tables disagree with plan");
        }
        summary.put("final_following", ids);
        summary.put("final_tweets", rows);
    }

    @Override protected Event commit(String name) { return Event.named(name); }
}
