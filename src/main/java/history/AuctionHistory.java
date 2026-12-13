package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Fixed auctions, append-only public bids and one atomic StoreBid. */
public final class AuctionHistory extends PredicateHistory<AuctionHistory.Event> {
    public static final String TYPE = "rubis-bid";
    public static final String FORMAT = "rubis-bid-history/v1";

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"id", "item", "bidder", "cents"}))
    public static class Bid {
        int id, item, bidder;
        long cents;
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"item", "count", "maxCents", "leader"}))
    public static class Item {
        int item, count;
        long maxCents;
        int leader;
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"mode", "readItem", "bid"}))
    public static class Input {
        String mode;
        int readItem;
        Bid bid;

        public boolean joined() { return "joined".equals(mode); }

        public boolean valid() {
            return (joined() || "split".equals(mode)) && readItem >= 1 && readItem <= 3
                    && bid != null && bid.item >= 1 && bid.item <= 3 && bid.id > 4
                    && bid.bidder > 0 && bid.cents > 0;
        }
    }

    // The monotonically increasing bid ID gives a reproducible insertion order, newest first.
    public static final List<Bid> PRELOAD = List.of(new Bid(4, 2, 21, 5000), new Bid(3, 1, 13, 1500),
            new Bid(2, 1, 12, 2000), new Bid(1, 1, 11, 1000));

    public static Item summarize(int item, List<Bid> bids) {
        var matches = bids.stream().filter(b -> b.item == item).collect(Collectors.toList());
        // Earliest bid wins ties. The most recent entry need not be the leader.
        var best = matches.stream().min(Comparator.comparingLong(Bid::getCents).reversed()
                .thenComparingInt(Bid::getId)).orElse(null);
        return new Item(item, matches.size(), best == null ? 0 : best.cents, best == null ? 0 : best.bidder);
    }

    public static List<Item> summaries(List<Bid> bids) {
        return List.of(summarize(1, bids), summarize(2, bids), summarize(3, bids));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Input input;
        public List<Item> items;
        public List<Bid> bids;
        public Integer bidCount;
        public Boolean complete;
        public Item previous;
        public Integer inserted, updated;

        public static Event named(String name) {
            var e = new Event();
            e.event = name;
            return e;
        }

        public static Event observed(String name, Input input, List<Item> items, List<Bid> bids) {
            var e = named(name);
            e.input = input;
            e.items = items;
            e.bids = bids;
            e.bidCount = bids == null ? null : bids.size();
            e.complete = true;
            return e;
        }

        private boolean validPayload(int itemCount, boolean hasBids) {
            if (itemCount == 0) {
                if (items != null) return false;
            } else if (items == null || items.size() != itemCount || items.stream().anyMatch(Objects::isNull)) {
                return false;
            }
            if (!hasBids) return bids == null && bidCount == null;
            return bids != null && Integer.valueOf(bids.size()).equals(bidCount)
                    && bids.stream().noneMatch(Objects::isNull);
        }
    }

    public static AuctionHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), AuctionHistory.class);
        if (h == null || !FORMAT.equals(h.format)) throw new IOException("Unsupported RUBiS bid history");
        return h;
    }

    public Input input() { return events.get(0).input; }
    public Event first() { return events.get(1); }
    public Event writer() { return events.get(2); }
    public Event second() { return events.get(4); }
    public String diffFile() { return "auction_diff.json"; }

    public static List<Bid> after(Bid added) {
        var bids = new ArrayList<>(PRELOAD);
        bids.add(0, added);
        return bids;
    }

    public List<Bid> history(boolean post) {
        var rows = post ? after(input().bid) : events.get(0).bids;
        return rows.stream().filter(b -> b.item == input().readItem).collect(Collectors.toList());
    }

    @Override
    public String incompleteReason() {
        var order = List.of("initial", "a_read_1", "b_store_bid", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing auction observations or commits";
        for (int i = 0; i < order.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed step " + order.get(i);
            if (i == 3 || i == 5) {
                if (e.input != null || e.complete != null || !e.validPayload(0, false)) return "Unexpected commit payload";
            } else {
                if (!Boolean.TRUE.equals(e.complete) || e.input == null || !e.input.valid() || !e.input.equals(input())) {
                    return "Incomplete or inconsistent " + e.event;
                }
                int count = i == 0 ? 3 : (i == 4 && !input().joined() ? 0 : 1);
                if (!e.validPayload(count, i != 1 || input().joined())) return "Missing or unexpected rows at " + e.event;
            }
            if (i != 2 && (e.previous != null || e.inserted != null || e.updated != null)) return "Unexpected write";
        }
        var init = events.get(0);
        if (!PRELOAD.equals(init.bids) || !summaries(PRELOAD).equals(init.items)) return "Unconfirmed initial auctions";
        var w = writer();
        var b = input().bid;
        if (!Integer.valueOf(1).equals(w.inserted) || !Integer.valueOf(1).equals(w.updated)
                || !List.of(b).equals(w.bids) || !summarize(b.item, PRELOAD).equals(w.previous)
                || !List.of(summarize(b.item, after(b))).equals(w.items)) return "Unconfirmed StoreBid effects";
        return null;
    }

    public Item initialItem() { return summarize(input().readItem, events.get(0).bids); }
    public Item finalItem() { return summarize(input().readItem, after(input().bid)); }

    public boolean matchesSnapshot() {
        var bids = history(false);
        var items = List.of(initialItem());
        return items.equals(first().items) && bids.equals(second().bids)
                && (!input().joined() || (bids.equals(first().bids) && items.equals(second().items)));
    }

    @Override
    public Map<String, Object> difference() {
        var diff = new LinkedHashMap<String, Object>();
        diff.put("input", input());
        diff.put("initial_item", initialItem());
        diff.put("after_item", finalItem());
        diff.put("first_item", first().items.get(0));
        if (input().joined()) {
            diff.put("first_bids", first().bids);
            diff.put("second_item", second().items.get(0));
        }
        var observed = summarize(input().readItem, second().bids);
        diff.put("second_bids", second().bids);
        diff.put("from_second_bids", observed);
        diff.put("first_item_matches_second_bids", first().items.get(0).equals(observed));
        diff.put("matches_snapshot", matchesSnapshot());
        return diff;
    }
}
