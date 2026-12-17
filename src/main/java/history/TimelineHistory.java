package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Viewer 1, a complete following list and a single atomic change to membership and/or tweets. */
public final class TimelineHistory extends PredicateHistory<TimelineHistory.Event> {
    public static final String TYPE = "twitter-timeline";
    public static final String FORMAT = "twitter-timeline-history/v1";
    public static final List<Integer> FOLLOWING = List.of(2, 3, 5);
    public static final List<Tweet> TWEETS = List.of(new Tweet(104, 4, "outside"), new Tweet(103, 2, "second"),
            new Tweet(102, 3, "update"), new Tweet(101, 2, "first"));

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"id", "author", "body"}))
    public static class Tweet {
        int id, author;
        String body;
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"mode", "action", "author"}))
    public static class Input {
        String mode, action;
        int author;

        public boolean joined() { return "joined".equals(mode); }
        public boolean posts() { return "post".equals(action) || action.endsWith("_post"); }
        public boolean changesEdge() { return !"post".equals(action); }
        public boolean follows() { return action.startsWith("follow"); }

        public boolean valid() {
            return (joined() || "split".equals(mode)) && author >= 2 && author <= 5 && action != null
                    && Set.of("post", "follow", "unfollow", "follow_post", "unfollow_post").contains(action)
                    && (!changesEdge() || follows() != FOLLOWING.contains(author));
        }

        public List<Integer> finalFollowing() {
            var result = new ArrayList<>(FOLLOWING);
            if (changesEdge()) {
                if (follows()) result.add(author);
                else result.remove(Integer.valueOf(author));
                result.sort(Integer::compareTo);
            }
            return result;
        }

        public List<Tweet> finalTweets() {
            var result = new ArrayList<>(TWEETS);
            if (posts()) result.add(0, new Tweet(105, author, "new"));
            return result;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Input input;
        public List<Integer> following, bound;
        public List<Tweet> tweets;
        public Integer followCount, tweetCount, edgeChanges, posts;
        public Boolean complete;

        public static Event named(String name) {
            var e = new Event();
            e.event = name;
            return e;
        }

        public static Event observed(String name, Input input, List<Integer> following, List<Tweet> tweets) {
            var e = named(name);
            e.input = input;
            e.following = following;
            e.tweets = tweets;
            e.followCount = following == null ? null : following.size();
            e.tweetCount = tweets == null ? null : tweets.size();
            e.complete = true;
            return e;
        }

        private boolean validRows(boolean edges, boolean messages) {
            if (edges) {
                if (following == null || !Integer.valueOf(following.size()).equals(followCount)
                        || following.stream().anyMatch(Objects::isNull)) return false;
            } else if (following != null || followCount != null) return false;
            if (!messages) return tweets == null && tweetCount == null;
            return tweets != null && Integer.valueOf(tweets.size()).equals(tweetCount)
                    && tweets.stream().noneMatch(Objects::isNull);
        }
    }

    public static TimelineHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), TimelineHistory.class);
        if (h == null || !FORMAT.equals(h.format)) throw new IOException("Unsupported Twitter timeline history");
        return h;
    }

    public Input input() { return events.get(0).input; }
    public Event first() { return events.get(1); }
    public Event writer() { return events.get(2); }
    public Event second() { return events.get(4); }
    public String diffFile() { return "timeline_diff.json"; }

    @Override
    public String incompleteReason() {
        var order = List.of("initial", "a_read_1", "b_change", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing timeline observations or commits";
        for (int i = 0; i < order.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed step " + order.get(i);
            if (i == 3 || i == 5) {
                if (e.input != null || e.complete != null || !e.validRows(false, false)) return "Unexpected commit payload";
            } else {
                if (!Boolean.TRUE.equals(e.complete) || e.input == null || !e.input.valid() || !e.input.equals(input())
                        || !e.validRows(i != 4 || input().joined(), i != 1 || input().joined())) {
                    return "Incomplete or inconsistent " + e.event;
                }
            }
            if (i == 4 && !input().joined()) {
                if (!first().following.equals(e.bound)) return "Tweet query did not bind the first following list";
            } else if (e.bound != null) return "Unexpected bound authors";
            if (i != 2 && (e.edgeChanges != null || e.posts != null)) return "Unexpected write";
        }
        if (!FOLLOWING.equals(events.get(0).following) || !TWEETS.equals(events.get(0).tweets)) {
            return "Unconfirmed initial timeline tables";
        }
        var w = writer();
        if (!input().finalFollowing().equals(w.following) || !input().finalTweets().equals(w.tweets)
                || !Integer.valueOf(input().changesEdge() ? 1 : 0).equals(w.edgeChanges)
                || !Integer.valueOf(input().posts() ? 1 : 0).equals(w.posts)) return "Unconfirmed timeline change";
        return null;
    }

    public static List<Tweet> visible(List<Integer> authors, List<Tweet> tweets) {
        return tweets.stream().filter(t -> authors.contains(t.author)).collect(Collectors.toList());
    }

    public List<Tweet> before() { return visible(FOLLOWING, TWEETS); }
    public List<Tweet> after() { return visible(writer().following, writer().tweets); }
    public List<Integer> secondAuthors() { return input().joined() ? second().following : second().bound; }

    public boolean matchesSnapshot() {
        return FOLLOWING.equals(first().following) && before().equals(second().tweets)
                && (!input().joined() || (before().equals(first().tweets) && FOLLOWING.equals(second().following)));
    }

    private static List<Integer> ids(List<Tweet> tweets) {
        return tweets.stream().map(Tweet::getId).collect(Collectors.toList());
    }

    @Override
    public Map<String, Object> difference() {
        var diff = new LinkedHashMap<String, Object>();
        diff.put("input", input());
        diff.put("first_following", first().following);
        diff.put("second_authors", secondAuthors());
        diff.put("final_following", writer().following);
        diff.put("before", ids(before()));
        diff.put("after", ids(after()));
        if (input().joined()) diff.put("first_tweets", ids(first().tweets));
        diff.put("observed", ids(second().tweets));
        var unexplained = new ArrayList<>(second().tweets);
        unexplained.removeAll(before());
        unexplained.removeAll(after());
        diff.put("visible_in_neither", ids(unexplained));
        diff.put("matches_snapshot", matchesSnapshot());
        return diff;
    }
}
