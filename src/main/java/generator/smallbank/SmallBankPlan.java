package generator.smallbank;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import generator.ExecutionPlan;
import history.History;
import history.Operation;
import util.HistoryFingerprint;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Explicit customer IDs replace name lookups. The text projection stores versions only. */
public final class SmallBankPlan implements ExecutionPlan.Registers {
    public static final String TEMPLATE = "smallbank/v1";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    private static class Document {
        public String template;
        public int accounts;
        public Long initialCents;
        public List<List<Command>> sessions;
    }

    public enum Kind { BALANCE, DEPOSIT_CHECKING, TRANSACT_SAVINGS, AMALGAMATE, WRITE_CHECK }

    private static class Command {
        public Kind type;
        public int account;
        public Integer target;
        public Long cents;

        void validate(int accounts) throws IOException {
            boolean transfer = type == Kind.AMALGAMATE;
            boolean amount = type != Kind.BALANCE && !transfer;
            if (type == null || account < 1 || account > accounts || transfer != (target != null)
                    || (transfer && (target == account || target < 1 || target > accounts))
                    || amount != (cents != null) || (amount && (cents == 0
                    || (type != Kind.TRANSACT_SAVINGS && cents < 0)))) {
                throw new IOException("Invalid SmallBank transaction");
            }
        }
    }

    private final Document data;
    private final byte[] input;
    private final List<Command> commands = new ArrayList<>();

    private SmallBankPlan(Document data, byte[] input) throws IOException {
        if (data == null || !TEMPLATE.equals(data.template) || data.accounts < 1
                || data.accounts > Integer.MAX_VALUE / 2 || data.initialCents == null || data.initialCents < 0
                || data.initialCents > Long.MAX_VALUE / (2L * data.accounts)
                || data.sessions == null || data.sessions.isEmpty()) throw new IOException("Invalid SmallBank plan");
        this.data = data;
        this.input = input.clone();
        for (var session : data.sessions) {
            if (session == null || session.isEmpty()) throw new IOException("Empty SmallBank session");
            for (var command : session) {
                if (command == null) throw new IOException("Missing SmallBank transaction");
                command.validate(data.accounts);
                commands.add(command);
            }
        }
    }

    public static SmallBankPlan parse(byte[] bytes) throws IOException {
        return new SmallBankPlan(JSON.readValue(bytes, Document.class), bytes);
    }

    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public int historyIndex() { return 1; }
    public Long seed() { return null; }
    public byte[] bytes() { return input.clone(); }
    public long initialCents() { return data.initialCents; }
    public int keys() { return 2 * data.accounts; }
    public Kind kind(long id) { return commands.get(Math.toIntExact(id - 1)).type; }
    public long amount(long id) { return commands.get(Math.toIntExact(id - 1)).cents; }

    public void applyTo(Properties config) {
        config.setProperty(Config.WORKLOAD_TYPE, "smallbank");
        config.setProperty(Config.WORKLOAD_KEY, Integer.toString(keys()));
        config.setProperty(Config.WORKLOAD_SESSION, Integer.toString(data.sessions.size()));
        for (String key : List.of(Config.WORKLOAD_SEED, Config.WORKLOAD_TRANSACTION, Config.WORKLOAD_OPERATION,
                Config.WORKLOAD_DISTRIBUTION, Config.WORKLOAD_READ_PROPORTION)) config.remove(key);
    }

    public History<Long, Long> newHistory() {
        var history = new History<Long, Long>();
        long id = 0;
        for (var source : data.sessions) {
            var session = history.addSession(history.getSessions().size() + 1);
            for (var command : source) {
                var txn = history.addTransaction(session, ++id);
                long checking = 2L * command.account;
                long savings = checking - 1;
                var keys = new ArrayList<Long>();
                if (command.type != Kind.DEPOSIT_CHECKING) keys.add(savings);
                if (command.type != Kind.TRANSACT_SAVINGS) keys.add(checking);
                if (command.type == Kind.AMALGAMATE) keys.add(2L * command.target);
                for (long key : keys) history.addOperation(txn, Operation.Type.READ, key, null);
                if (command.type == Kind.BALANCE) continue;
                if (command.type == Kind.WRITE_CHECK) keys.remove(0);
                for (long key : keys) history.addOperation(txn, Operation.Type.WRITE, key, id);
            }
        }
        return history;
    }
}
