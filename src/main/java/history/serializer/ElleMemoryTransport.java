package history.serializer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import history.History;
import history.Operation;
import history.Session;
import history.Transaction;
import history.loader.ElleHistoryLoader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lossless internal transport for in-memory Elle histories passed to an isolated worker JVM when no
 * verbatim source snapshot file is available. Unlike external EDN serializers (which omit abortedWrites
 * and rely on process-to-dense-session renumbering), this format preserves:
 * <ul>
 *   <li>sessions map keys, session ids, session iteration order and per-session transaction list order;</li>
 *   <li>transactions map keys, insertion order, transaction ids, success flags and exact op order/ids;</li>
 *   <li>complete ElleValue per operation, distinguishing list == null from list == [] (and lastElement);</li>
 *   <li>the full abortedWrites set (keys and full values) and the exact keySet.</li>
 * </ul>
 * Never used for external Elle tooling or archived bug_hist.edn files.
 */
public final class ElleMemoryTransport {
    public static final String FORMAT = "isovista-elle-memory/v1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private ElleMemoryTransport() {
    }

    public static void write(History<?, ?> history, Path target) throws IOException {
        ObjectNode root = JSON.createObjectNode();
        root.put("format", FORMAT);

        ArrayNode sessionsNode = root.putArray("sessions");
        for (var entry : history.getSessions().entrySet()) {
            ObjectNode s = sessionsNode.addObject();
            s.put("mapKey", entry.getKey());
            s.put("id", entry.getValue().getId());
            ArrayNode txns = s.putArray("transactions");
            for (Transaction<?, ?> txn : entry.getValue().getTransactions()) {
                ObjectNode t = txns.addObject();
                t.put("mapKey", findTransactionMapKey(history, txn));
                t.put("id", txn.getId());
                t.put("success", txn.isSuccess());
                ArrayNode ops = t.putArray("ops");
                for (Operation<?, ?> op : txn.getOps()) {
                    ObjectNode o = ops.addObject();
                    o.put("id", op.getId());
                    o.put("type", op.getType().name());
                    o.put("key", requireInteger(op.getKey(), "op.key"));
                    putValue(o, requireElleValue(op.getValue()));
                }
            }
        }

        ArrayNode orderNode = root.putArray("transactionOrder");
        for (Long key : history.getTransactions().keySet()) {
            orderNode.add(key);
        }

        ArrayNode abortedNode = root.putArray("abortedWrites");
        for (Object item : history.getAbortedWrites()) {
            if (!(item instanceof javafx.util.Pair)) {
                throw new IllegalArgumentException("Unexpected abortedWrites entry type: "
                        + (item == null ? "null" : item.getClass().getName()));
            }
            javafx.util.Pair<?, ?> pair = (javafx.util.Pair<?, ?>) item;
            ObjectNode a = abortedNode.addObject();
            a.put("key", requireInteger(pair.getKey(), "abortedWrites.key"));
            putValue(a, requireElleValue(pair.getValue()));
        }

        ArrayNode keysNode = root.putArray("keys");
        for (Object key : history.getKeySet()) {
            keysNode.add(requireInteger(key, "keySet"));
        }

        JSON.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), root);
    }

    public static History<Integer, ElleHistoryLoader.ElleValue> read(Path source) throws IOException {
        JsonNode root;
        try {
            root = JSON.readTree(source.toFile());
        } catch (IOException | RuntimeException e) {
            throw new IOException("Cannot parse Elle memory transport file " + source + ": " + e.getMessage(), e);
        }
        if (root == null || !root.isObject() || !FORMAT.equals(root.path("format").asText(null))) {
            throw new IllegalArgumentException("Not an " + FORMAT + " transport file: " + source);
        }
        try {
            return decode(root);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid Elle memory transport content: " + e.getMessage(), e);
        }
    }

    private static History<Integer, ElleHistoryLoader.ElleValue> decode(JsonNode root) {
        var copy = new History<Integer, ElleHistoryLoader.ElleValue>();
        JsonNode sessionsNode = requiredArray(root, "sessions");
        Map<Long, Transaction<Integer, ElleHistoryLoader.ElleValue>> byTxnMapKey = new HashMap<>();
        Set<Long> seenTxnMapKeys = new HashSet<>();
        Set<Long> seenSessionMapKeys = new HashSet<>();

        for (JsonNode sNode : sessionsNode) {
            long sessionMapKey = requiredLong(sNode, "mapKey");
            long sessionId = requiredLong(sNode, "id");
            if (!seenSessionMapKeys.add(sessionMapKey)) {
                throw new IllegalArgumentException("Duplicate session map key " + sessionMapKey);
            }
            var session = new Session<Integer, ElleHistoryLoader.ElleValue>(sessionId);
            copy.getSessions().put(sessionMapKey, session);
            for (JsonNode tNode : requiredArray(sNode, "transactions")) {
                long txnMapKey = requiredLong(tNode, "mapKey");
                long txnId = requiredLong(tNode, "id");
                if (!seenTxnMapKeys.add(txnMapKey)) {
                    throw new IllegalArgumentException("Duplicate transaction map key " + txnMapKey);
                }
                var txn = new Transaction<Integer, ElleHistoryLoader.ElleValue>(txnId, session);
                txn.setSuccess(requiredBoolean(tNode, "success"));
                for (JsonNode oNode : requiredArray(tNode, "ops")) {
                    Integer opId = requiredIntBoxed(oNode, "id");
                    Operation.Type type;
                    try {
                        type = Operation.Type.valueOf(requiredString(oNode, "type"));
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("Unknown operation type in transport", e);
                    }
                    Integer key = requiredIntBoxed(oNode, "key");
                    ElleHistoryLoader.ElleValue value = readValue(oNode);
                    txn.getOps().add(new Operation<>(type, key, value, txn, opId));
                }
                session.getTransactions().add(txn);
                byTxnMapKey.put(txnMapKey, txn);
            }
        }

        Set<Long> placed = new HashSet<>();
        for (JsonNode keyNode : requiredArray(root, "transactionOrder")) {
            if (!keyNode.isIntegralNumber()) {
                throw new IllegalArgumentException("transactionOrder entries must be integers");
            }
            long mapKey = keyNode.asLong();
            Transaction<Integer, ElleHistoryLoader.ElleValue> txn = byTxnMapKey.get(mapKey);
            if (txn == null || !placed.add(mapKey)) {
                throw new IllegalArgumentException("transactionOrder has unknown or duplicate key " + mapKey);
            }
            copy.getTransactions().put(mapKey, txn);
        }
        if (placed.size() != byTxnMapKey.size()) {
            throw new IllegalArgumentException("transactionOrder omits transactions");
        }

        for (JsonNode aNode : requiredArray(root, "abortedWrites")) {
            copy.addAbortedWrite(requiredIntBoxed(aNode, "key"), readValue(aNode));
        }
        for (JsonNode keyNode : requiredArray(root, "keys")) {
            if (!keyNode.isIntegralNumber()) {
                throw new IllegalArgumentException("keySet entries must be integers");
            }
            copy.getKeySet().add(keyNode.intValue());
        }
        return copy;
    }

    private static void putValue(ObjectNode node, ElleHistoryLoader.ElleValue value) {
        if (value.getLastElement() == null) {
            node.putNull("last");
        } else {
            node.put("last", value.getLastElement());
        }
        if (value.getList() == null) {
            node.putNull("list");
        } else {
            ArrayNode list = node.putArray("list");
            for (Integer item : value.getList()) {
                if (item == null) {
                    list.addNull();
                } else {
                    list.add(item);
                }
            }
        }
    }

    private static ElleHistoryLoader.ElleValue readValue(JsonNode node) {
        JsonNode lastNode = node.get("last");
        Integer last = lastNode == null || lastNode.isNull() ? null : requiredIntValue(lastNode, "last");
        JsonNode listNode = node.get("list");
        List<Integer> list = null;
        if (listNode != null && !listNode.isNull()) {
            if (!listNode.isArray()) {
                throw new IllegalArgumentException("list field must be array or null");
            }
            list = new ArrayList<>();
            for (JsonNode item : listNode) {
                list.add(item == null || item.isNull() ? null : requiredIntValue(item, "list item"));
            }
        }
        return new ElleHistoryLoader.ElleValue(last, list);
    }

    private static long findTransactionMapKey(History<?, ?> history, Transaction<?, ?> txn) {
        for (var e : history.getTransactions().entrySet()) {
            if (e.getValue() == txn) {
                return e.getKey();
            }
        }
        throw new IllegalArgumentException("Session transaction list contains a transaction not in transactions map: "
                + txn.getId());
    }

    private static Integer requireInteger(Object value, String label) {
        if (value instanceof Integer) {
            return (Integer) value;
        }
        throw new IllegalArgumentException(label + " must be Integer for Elle transport, got "
                + (value == null ? "null" : value.getClass().getName()));
    }

    private static ElleHistoryLoader.ElleValue requireElleValue(Object value) {
        if (value instanceof ElleHistoryLoader.ElleValue) {
            return (ElleHistoryLoader.ElleValue) value;
        }
        throw new IllegalArgumentException("Elle op/aborted value must be ElleValue, got "
                + (value == null ? "null" : value.getClass().getName()));
    }

    private static JsonNode requiredArray(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException("Missing or non-array field " + field);
        }
        return node;
    }

    private static String requiredString(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isTextual()) {
            throw new IllegalArgumentException("Missing or non-string field " + field);
        }
        return node.asText();
    }

    private static long requiredLong(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isIntegralNumber()) {
            throw new IllegalArgumentException("Missing or non-integer field " + field);
        }
        return node.asLong();
    }

    private static boolean requiredBoolean(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || !node.isBoolean()) {
            throw new IllegalArgumentException("Missing or non-boolean field " + field);
        }
        return node.asBoolean();
    }

    private static Integer requiredIntBoxed(JsonNode parent, String field) {
        JsonNode node = parent.get(field);
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException("Missing required integer field " + field);
        }
        return requiredIntValue(node, field);
    }

    private static int requiredIntValue(JsonNode node, String field) {
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new IllegalArgumentException("Field " + field + " must be a 32-bit integer");
        }
        return node.asInt();
    }
}
