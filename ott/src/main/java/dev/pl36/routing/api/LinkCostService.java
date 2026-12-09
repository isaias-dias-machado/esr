package dev.pl36.routing.api;

/**
 * The current cost bucket of each direct link — the code-side refinement
 * of the spec's {@code weights} (see tlaplus/spec.tla, header section
 * "Pesos").
 *
 * <p>Purpose: give the routing step its edge weight (the spec's
 * {@code EdgeW(n, m)}): one bucket per direct neighbour, derived from
 * measured RTT samples.</p>
 *
 * <p>Invariants: the bucket is in the spec's WeightRange {1, 2, 3} — never
 * 0, never absent — matching the spec's positive-weight assumption; the
 * bucket only changes when the smoothed latency crosses a threshold with
 * hysteresis (a noisy link must not flap buckets).</p>
 *
 * <p>Failure modes: no samples yet yields the default bucket (the honest
 * "unknown"); a dead neighbour's bucket is irrelevant (only alive
 * neighbours are consulted) and resets on reconnect.</p>
 */
public interface LinkCostService {

    /**
     * Purpose: the current weight bucket of the link to a direct neighbour.
     *
     * @param neighbourId a declared neighbour of this node
     * @return 1..3 (the spec's WeightRange; MaxWeight is 3)
     */
    int weight(int neighbourId);

    /**
     * Purpose: the smoothed RTT for evidence logs (raw measurement, not the
     * bucket).
     *
     * @return smoothed RTT millis, or -1 if no sample was ever taken
     */
    long smoothedLatencyMillis(int neighbourId);
}
