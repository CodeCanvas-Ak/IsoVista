package generator.general;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import generator.ExecutionPlan;
import history.History;
import history.Operation;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;

/** A plan owns its wire data. JDBC receives a fresh, mutable History on every call. */
public final class TransactionPlan implements ExecutionPlan.Registers {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    private final Document data;

    @JsonPropertyOrder({"version", "template", "generator", "parameters", "distributionParameters",
            "historyIndex", "instanceId", "planSeed", "waits", "sessions"})
    private static class Document {
        public int version;
        public String template;
        public String generator;
        public PlanSpec parameters;
        public String distributionParameters;
        public int historyIndex;
        public String instanceId;
        public long planSeed;
        public List<Object> waits;
        public List<Session> sessions;
    }

    @JsonPropertyOrder({"id", "transactions"})
    private static class Session {
        public int id;
        public List<Txn> transactions = new ArrayList<>();
    }

    @JsonPropertyOrder({"id", "operations"})
    private static class Txn {
        public int id;
        public List<Step> operations = new ArrayList<>();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonPropertyOrder({"type", "key", "value"})
    private static class Step {
        public Operation.Type type;
        public int key;
        public Integer value;
    }

    private TransactionPlan(Document data) {
        this.data = data;
    }

    /** Negative samples represent reads. Assign write values only after restoring session order. */
    static TransactionPlan assemble(PlanSpec spec, int index, int[][] samples) {
        var doc = new Document();
        doc.version = 1;
        doc.template = spec.template();
        doc.generator = spec.generator();
        doc.parameters = spec;
        doc.distributionParameters = spec.distributionParameters();
        doc.historyIndex = index;
        doc.instanceId = spec.instanceId(index);
        doc.planSeed = PlanSpec.seedOf(doc.instanceId);
        doc.waits = List.of();
        doc.sessions = new ArrayList<>();
        var counts = new HashMap<Integer, Integer>();
        int txnId = 0;
        for (int[] sessionSamples : samples) {
            var session = new Session();
            session.id = doc.sessions.size() + 1;
            doc.sessions.add(session);
            int offset = 0;
            for (int t = 0; t < spec.getTransactions(); t++) {
                var txn = new Txn();
                txn.id = ++txnId;
                session.transactions.add(txn);
                for (int o = 0; o < spec.getOperations(); o++) {
                    int sample = sessionSamples[offset++];
                    var step = new Step();
                    step.key = Math.abs(sample);
                    step.type = sample < 0 ? Operation.Type.READ : Operation.Type.WRITE;
                    if (sample > 0) step.value = counts.merge(step.key, 1, Integer::sum);
                    txn.operations.add(step);
                }
            }
        }
        return new TransactionPlan(doc);
    }

    public PlanSpec parameters() { return data.parameters; }
    public String instanceId() { return data.instanceId; }
    public int historyIndex() { return data.historyIndex; }

    public History<Long, Long> newHistory() {
        var history = new History<Long, Long>();
        for (var source : data.sessions) {
            var session = history.addSession(source.id);
            for (var txn : source.transactions) {
                var pending = history.addTransaction(session, txn.id);
                for (var step : txn.operations) {
                    history.addOperation(pending, step.type, (long) step.key,
                            step.value == null ? null : step.value.longValue());
                }
            }
        }
        return history;
    }

    public byte[] bytes() throws IOException {
        return (JSON.writeValueAsString(data) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public void applyTo(Properties config) { data.parameters.applyTo(config); }
    public Long seed() { return data.parameters.getSeed(); }

    public static TransactionPlan load(Path path, String expectedHash) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        if (expectedHash != null && !HistoryFingerprint.sha256(bytes).equalsIgnoreCase(expectedHash)) {
            throw new IOException("Plan SHA-256 mismatch: " + path);
        }
        return parse(bytes);
    }

    public static TransactionPlan parse(byte[] bytes) throws IOException {
        var plan = new TransactionPlan(JSON.readValue(bytes, Document.class));
        plan.validate();
        // Reject coercions, duplicate fields, explicit null read values and noncanonical encodings.
        require(Arrays.equals(bytes, plan.bytes()), "noncanonical plan bytes");
        return plan;
    }

    private void validate() throws IOException {
        require(data != null && data.version == 1 && data.parameters != null
                && data.parameters.template().equals(data.template), "unsupported version");
        var spec = data.parameters;
        require(data.historyIndex > 0, "invalid history index");
        String expectedId;
        boolean variable = "directed/v2".equals(data.generator);
        if (variable || "directed/v1".equals(data.generator)) {
            // Synthesized steps are not samples from the general generator.
            require(PlanSpec.TEMPLATE.equals(data.template) && spec.getSampling() == null
                    && "uniform".equals(spec.getDistribution()), "invalid directed parameters");
            expectedId = HistoryFingerprint.sha256(JSON.writeValueAsBytes(new Object[]{
                    data.generator, spec, data.historyIndex, data.sessions}));
        } else {
            require(spec.generator().equals(data.generator), "unsupported version");
            expectedId = spec.instanceId(data.historyIndex);
        }
        require(expectedId.equals(data.instanceId)
                && data.planSeed == PlanSpec.seedOf(data.instanceId)
                && spec.distributionParameters().equals(data.distributionParameters), "invalid plan identity");
        require(data.waits != null && data.waits.isEmpty(), "synchronization requires a supporting executor");
        require(data.sessions != null && data.sessions.size() == spec.getSessions(), "session count");
        int sessionId = 0;
        int txnId = 0;
        int longestSession = 0;
        int longestTxn = 0;
        long operations = 0;
        long reads = 0;
        var counts = new HashMap<Integer, Integer>();
        for (var session : data.sessions) {
            require(session != null && session.id == ++sessionId && session.transactions != null
                    && !session.transactions.isEmpty()
                    && (variable || session.transactions.size() == spec.getTransactions()),
                    "session ID or transaction count");
            longestSession = Math.max(longestSession, session.transactions.size());
            for (var txn : session.transactions) {
                require(txn != null && txn.id == ++txnId && txn.operations != null
                        && !txn.operations.isEmpty()
                        && (variable || txn.operations.size() == spec.getOperations()),
                        "transaction ID or operation count");
                longestTxn = Math.max(longestTxn, txn.operations.size());
                operations += txn.operations.size();
                for (var step : txn.operations) {
                    require(step != null && step.type != null && step.key > 0 && step.key <= spec.getKeys(),
                            "operation type or key");
                    if (step.type == Operation.Type.READ) {
                        reads++;
                        require(step.value == null && spec.getReadRatio() > 0, "invalid read");
                    } else {
                        require(spec.getReadRatio() < 1 && counts.merge(step.key, 1, Integer::sum).equals(step.value),
                                "invalid write sequence");
                    }
                }
            }
        }
        // v2 describes the actual non-rectangular plan by its two maxima.
        if (variable) {
            require(longestSession == spec.getTransactions() && longestTxn == spec.getOperations()
                    && (double) reads / operations == spec.getReadRatio(), "invalid directed dimensions");
        }
    }

    private static void require(boolean ok, String problem) throws IOException {
        if (!ok) throw new IOException("Invalid transaction plan: " + problem);
    }
}
