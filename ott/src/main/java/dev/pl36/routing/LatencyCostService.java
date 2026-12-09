package dev.pl36.routing;

import dev.pl36.routing.api.LinkCostService;

import java.util.HashMap;
import java.util.Map;

/**
 * The link-cost service: RTT samples in, WeightRange buckets out — the
 * refinement of the spec's {@code weights} (spec.tla, header "Pesos").
 *
 * <p>Purpose: maintain one smoothed RTT (EWMA) and one weight bucket per
 * direct neighbour. The spec's EdgeFault/HealEdge are realized here as
 * the smoothed one-way estimate (RTT/2) crossing the thresholds — they
 * are the environment, never code actions, and no fault counter exists.</p>
 *
 * <p>Invariants: the bucket is always 1..3 (positive weights only, as the
 * spec's convergence argument requires); a bucket changes ONLY on
 * crossing a threshold outside the hysteresis band, so a noisy link cannot
 * flap; the bucket persists while no new samples arrive.</p>
 *
 * <p>Failure modes: an outlier sample is damped by the EWMA; before the
 * first sample the honest default bucket (2, "unknown") is reported;
 * {@link #reset} returns a neighbour to the default (reconnect =
 * fresh).</p>
 */
public final class LatencyCostService implements LinkCostService {

    /** Default weight bucket before any sample: the honest "unknown". */
    public static final int DEFAULT_BUCKET = 2;

    /** The spec's MaxWeight — the bucket EdgeFault pushes a link to. */
    public static final int MAX_WEIGHT = 3;

    public static final double DEFAULT_EWMA_ALPHA = 0.3;
    public static final long DEFAULT_LOW_THRESHOLD_MILLIS = 25;
    public static final long DEFAULT_HIGH_THRESHOLD_MILLIS = 100;

    private record SampleState(double smoothedRttMillis, int bucket) {
    }

    private final double ewmaAlpha;
    private final long lowThresholdOneWayMillis;
    private final long highThresholdOneWayMillis;
    private final Map<Integer, SampleState> samples = new HashMap<>();

    public LatencyCostService() {
        this(DEFAULT_EWMA_ALPHA, DEFAULT_LOW_THRESHOLD_MILLIS, DEFAULT_HIGH_THRESHOLD_MILLIS);
    }

    /**
     * @param ewmaAlpha                 weight of each new sample in the
     *                                  smoothed RTT (0 &lt; alpha &lt; 1)
     * @param lowThresholdOneWayMillis  at or below: bucket 1 (the
     *                                  HealEdge crossing)
     * @param highThresholdOneWayMillis at or above: bucket 3 (the
     *                                  EdgeFault crossing); between the
     *                                  two: keep the previous bucket
     */
    public LatencyCostService(double ewmaAlpha, long lowThresholdOneWayMillis, long highThresholdOneWayMillis) {
        this.ewmaAlpha = ewmaAlpha;
        this.lowThresholdOneWayMillis = lowThresholdOneWayMillis;
        this.highThresholdOneWayMillis = highThresholdOneWayMillis;
    }

    /**
     * Purpose: feed one RTT measurement of the link (a probe/echo round;
     * both timestamps are this process's own clock).
     */
    public synchronized void noteRttSample(int neighbourId, long rttMillis) {
        SampleState state = samples.get(neighbourId);
        double smoothed = state == null
                ? rttMillis
                : (1 - ewmaAlpha) * state.smoothedRttMillis() + ewmaAlpha * rttMillis;
        long oneWayMillis = Math.round(smoothed / 2.0);
        int bucket;
        if (oneWayMillis <= lowThresholdOneWayMillis) {
            bucket = 1;
        } else if (oneWayMillis >= highThresholdOneWayMillis) {
            bucket = MAX_WEIGHT;
        } else {
            bucket = state == null ? DEFAULT_BUCKET : state.bucket(); // hysteresis band
        }
        samples.put(neighbourId, new SampleState(smoothed, bucket));
    }

    /**
     * Purpose: forget a neighbour's samples — reconnects start fresh, like
     * the spec's JoinNode.
     */
    public synchronized void reset(int neighbourId) {
        samples.remove(neighbourId);
    }

    @Override
    public synchronized int weight(int neighbourId) {
        SampleState state = samples.get(neighbourId);
        return state == null ? DEFAULT_BUCKET : state.bucket();
    }

    @Override
    public synchronized long smoothedLatencyMillis(int neighbourId) {
        SampleState state = samples.get(neighbourId);
        return state == null ? -1 : Math.round(state.smoothedRttMillis());
    }
}
