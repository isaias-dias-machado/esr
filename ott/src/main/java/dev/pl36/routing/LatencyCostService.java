package dev.pl36.routing;

import dev.pl36.routing.api.LinkCostService;

import java.util.HashMap;
import java.util.Map;

/**
 * The link-cost service: RTT samples in, microsecond costs out — the
 * refinement of the spec's {@code weights} (spec.tla, header "Pesos").
 *
 * <p>Purpose: maintain one smoothed RTT (EWMA) per direct neighbour and
 * expose the link cost as the smoothed ONE-WAY latency in microseconds
 * (RTT/2), clamped to a minimum of 1. The spec's EdgeFault/HealEdge are
 * realized here as the measured latency rising/falling — they are the
 * environment, never code actions, and no fault counter exists.</p>
 *
 * <p>Invariants: the cost is always a positive integer (the spec's
 * positive-weight assumption) and STRICTLY MONOTONE in the smoothed
 * one-way latency — every microsecond of difference changes the cost, so
 * two routes with different total latency never tie on cost. That is the
 * sensitivity the CORE demo needs: link delays there are configured in
 * microseconds and are deterministic, so the cost tracks them exactly.
 * There is deliberately NO hysteresis band: a deadband would hide small
 * real changes; the EWMA alone damps scheduling noise.</p>
 *
 * <p>Failure modes: an outlier sample is damped by the EWMA (one spike
 * moves the cost by alpha's share of it, not the whole spike); before the
 * first sample the honest default cost (defaultCostMicros, "unknown") is
 * reported; {@link #reset} returns a neighbour to the default
 * (reconnect = fresh).</p>
 */
public final class LatencyCostService implements LinkCostService {

    /** Default cost before any sample: the honest "unknown" (1 ms in µs). */
    public static final int DEFAULT_COST_MICROS = 1_000;

    /** Minimum link cost — a link is never free (positive weights only). */
    public static final int MIN_COST_MICROS = 1;

    public static final double DEFAULT_EWMA_ALPHA = 0.3;

    private record SampleState(double smoothedRttMicros, int costMicros) {
    }

    private final double ewmaAlpha;
    private final long defaultCostMicros;
    private final Map<Integer, SampleState> samples = new HashMap<>();

    public LatencyCostService() {
        this(DEFAULT_EWMA_ALPHA, DEFAULT_COST_MICROS);
    }

    /**
     * @param ewmaAlpha         weight of each new sample in the smoothed
     *                          RTT (0 &lt; alpha &lt; 1)
     * @param defaultCostMicros cost reported before the first sample
     *                          (the honest "unknown")
     */
    public LatencyCostService(double ewmaAlpha, long defaultCostMicros) {
        this.ewmaAlpha = ewmaAlpha;
        this.defaultCostMicros = defaultCostMicros;
    }

    /**
     * Purpose: feed one RTT measurement of the link in MICROSECONDS (a
     * probe/echo round; both timestamps are this process's own clock).
     * The costed quantity is the one-way estimate, half the smoothed RTT.
     */
    public synchronized void noteRttSample(int neighbourId, long rttMicros) {
        SampleState state = samples.get(neighbourId);
        double smoothed = state == null
                ? rttMicros
                : (1 - ewmaAlpha) * state.smoothedRttMicros() + ewmaAlpha * rttMicros;
        long oneWayMicros = Math.round(smoothed / 2.0);
        long cost = Math.max(MIN_COST_MICROS, oneWayMicros);
        int costMicros = (int) Math.min(Integer.MAX_VALUE, cost);
        samples.put(neighbourId, new SampleState(smoothed, costMicros));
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
        if (state != null) {
            return state.costMicros();
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(MIN_COST_MICROS, defaultCostMicros));
    }

    @Override
    public synchronized long smoothedLatencyMicros(int neighbourId) {
        SampleState state = samples.get(neighbourId);
        return state == null ? -1 : Math.round(state.smoothedRttMicros());
    }
}
