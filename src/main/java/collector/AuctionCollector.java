package collector;

import generator.rubis.AuctionPlan;
import history.AuctionHistory;
import history.AuctionHistory.Bid;
import history.AuctionHistory.Event;
import history.AuctionHistory.Item;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One StoreBid between the two statements of a split or repeated auction read. */
public final class AuctionCollector extends PredicateCollector<AuctionPlan, Event> {
    private final String prefix = "dbtest.rb_" + UUID.randomUUID().toString().replace("-", "");
    private final String items = prefix + "_items", bids = prefix + "_bids";
    private final String summaries = "SELECT id,nb_bids,max_bid,leader FROM " + items;
    private final String records = "SELECT id,item_id,bidder,cents FROM " + bids;
    private final String byItem = records + " WHERE item_id=? ORDER BY id DESC";
    private final String joined = "SELECT i.id,i.nb_bids,i.max_bid,i.leader,b.id,b.item_id,b.bidder,b.cents FROM "
            + items + " i LEFT JOIN " + bids + " b ON i.id=b.item_id WHERE i.id=? ORDER BY b.id DESC";
    private final String insert = "INSERT INTO " + bids + " (id,item_id,bidder,cents) VALUES (?,?,?,?)";
    private final String update = "UPDATE " + items + " SET nb_bids=nb_bids+1,"
            + " leader=CASE WHEN max_bid < ? THEN ? ELSE leader END,"
            + " max_bid=CASE WHEN max_bid < ? THEN ? ELSE max_bid END WHERE id=?";

    public AuctionCollector() {
        super(new AuctionHistory(), AuctionHistory.FORMAT);
        summary.put("summary_sql", summaries + " WHERE id=?");
        summary.put("history_sql", byItem);
        summary.put("joined_sql", joined);
        summary.put("insert_sql", insert);
        summary.put("update_sql", update);
    }

    private List<Item> items(Connection db, Integer id) throws SQLException {
        var rows = new ArrayList<Item>();
        try (var q = id == null ? prepareSql(db, summaries + " ORDER BY id")
                : prepareSql(db, summaries + " WHERE id=?", id); var r = q.executeQuery()) {
            while (r.next()) rows.add(new Item(r.getInt(1), r.getInt(2), r.getLong(3), r.getInt(4)));
        }
        return rows;
    }

    private static List<Bid> bids(Connection db, String sql, Object... args) throws SQLException {
        var rows = new ArrayList<Bid>();
        try (var q = prepareSql(db, sql, args); var r = q.executeQuery()) {
            while (r.next()) rows.add(new Bid(r.getInt(1), r.getInt(2), r.getInt(3), r.getLong(4)));
        }
        return rows;
    }

    private int append(Connection db, Bid bid) throws SQLException {
        return changeOne(db, insert, bid.getId(), bid.getItem(), bid.getBidder(), bid.getCents());
    }

    @Override
    protected Event initialize(Connection setup, AuctionPlan plan, Tables tables) throws SQLException {
        tables.create(items, "id INT PRIMARY KEY, nb_bids INT NOT NULL, max_bid BIGINT NOT NULL, leader INT NOT NULL");
        tables.create(bids, "id INT PRIMARY KEY, item_id INT NOT NULL, bidder INT NOT NULL, cents BIGINT NOT NULL");
        for (var item : AuctionHistory.summaries(AuctionHistory.PRELOAD)) {
            changeOne(setup, "INSERT INTO " + items + " VALUES (?,?,?,?)", item.getItem(), item.getCount(),
                    item.getMaxCents(), item.getLeader());
        }
        for (var bid : AuctionHistory.PRELOAD) append(setup, bid);
        var initial = Event.observed("initial", plan.input(), items(setup, null), bids(setup, records + " ORDER BY id DESC"));
        if (!AuctionHistory.PRELOAD.equals(initial.bids) || !AuctionHistory.summaries(initial.bids).equals(initial.items)) {
            throw new SQLException("Unexpected auction preload");
        }
        return initial;
    }

    @Override
    protected Event read(Connection reader, AuctionPlan plan, String name) throws SQLException {
        var p = plan.input();
        int id = p.getReadItem();
        if (!p.joined()) {
            return "a_read_1".equals(name) ? Event.observed(name, p, items(reader, id), null)
                    : Event.observed(name, p, null, bids(reader, byItem, id));
        }
        var metadata = new ArrayList<Item>();
        var history = new ArrayList<Bid>();
        try (var q = prepareSql(reader, joined, id); var r = q.executeQuery()) {
            while (r.next()) {
                var item = new Item(r.getInt(1), r.getInt(2), r.getLong(3), r.getInt(4));
                if (metadata.isEmpty()) metadata.add(item);
                else if (!metadata.get(0).equals(item)) throw new SQLException("Inconsistent joined summary");
                int bidId = r.getInt(5);
                if (!r.wasNull()) history.add(new Bid(bidId, r.getInt(6), r.getInt(7), r.getLong(8)));
            }
        }
        return Event.observed(name, p, metadata, history);
    }

    @Override
    protected Event write(Connection writer, AuctionPlan plan) throws SQLException {
        var b = plan.input().getBid();
        var previous = items(writer, b.getItem()).get(0);
        int inserted = append(writer, b);
        int updated = changeOne(writer, update, b.getCents(), b.getBidder(), b.getCents(), b.getCents(), b.getItem());
        var event = Event.observed("b_store_bid", plan.input(), items(writer, b.getItem()),
                bids(writer, records + " WHERE id=?", b.getId()));
        event.previous = previous;
        event.inserted = inserted;
        event.updated = updated;
        return event;
    }

    @Override
    protected void auditFinal(Connection setup, AuctionPlan plan) throws SQLException {
        var finalBids = bids(setup, records + " ORDER BY id DESC");
        var finalItems = items(setup, null);
        if (!AuctionHistory.after(plan.input().getBid()).equals(finalBids)
                || !AuctionHistory.summaries(finalBids).equals(finalItems)) {
            throw new SQLException("Committed auction summary disagrees with bid history");
        }
        summary.put("final_items", finalItems);
        summary.put("final_bids", finalBids);
    }

    @Override protected Event commit(String name) { return Event.named(name); }
}
