package generator.general;

import generator.Generator;
import history.History;
import org.apache.commons.math3.distribution.IntegerDistribution;
import org.apache.commons.math3.distribution.UniformIntegerDistribution;
import org.apache.commons.math3.distribution.ZipfDistribution;
import org.apache.commons.math3.random.Well19937c;

import java.util.Properties;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

public class GeneralGenerator implements Generator<Long, Long> {
    private final PlanSpec spec;

    public GeneralGenerator(Properties config) {
        this(PlanSpec.from(config));
    }

    public GeneralGenerator(PlanSpec spec) {
        this.spec = spec;
    }

    @Override
    public History<Long, Long> generate() {
        return plan(1).newHistory();
    }

    public TransactionPlan plan(int historyIndex) {
        long seed = PlanSpec.seedOf(spec.instanceId(historyIndex));
        // Ordered terminal operation. Sampling completion order cannot affect IDs or values.
        int[][] samples = IntStream.range(0, spec.getSessions()).parallel()
                .mapToObj(i -> sampleSession(seed, i + 1)).toArray(int[][]::new);
        return TransactionPlan.assemble(spec, historyIndex, samples);
    }

    private int[] sampleSession(long seed, int session) {
        var reads = stream(seed, session, 0);
        var rng = stream(seed, session, 1);
        IntegerDistribution keys;
        switch (spec.getDistribution()) {
            case "uniform":
                keys = new UniformIntegerDistribution(rng, 1, spec.getKeys());
                break;
            case "zipf":
                keys = new ZipfDistribution(rng, spec.getKeys(), PlanSpec.ZIPF_EXPONENT);
                break;
            case "hotspot":
                keys = new HotspotIntegerDistribution(rng, 1, spec.getKeys(), PlanSpec.HOT_FRACTION);
                break;
            default:
                throw new IllegalStateException(spec.getDistribution());
        }
        int[] samples = new int[spec.getTransactions() * spec.getOperations()];
        for (int i = 0; i < samples.length; i++) {
            int key = keys.sample();
            samples[i] = reads.nextDouble() < spec.getReadRatio() ? -key : key;
        }
        return samples;
    }

    private Well19937c stream(long seed, int session, int purpose) {
        if (spec.getSampling() != null) {
            // Mix the stream index before WELL initialization. Adjacent session IDs in
            // separate seed words can otherwise correlate the first draws (v1).
            long index = 2L * (session - 1) + purpose;
            return new Well19937c(new SplittableRandom(seed + index).nextLong());
        }
        return new Well19937c(new int[]{(int) (seed >>> 32), (int) seed, session, purpose});
    }
}
