package dev.pl36.routing.api;

/**
 * The current cost of each direct link — the code-side refinement
 * of the spec's {@code weights} (see tlaplus/spec.tla, header section
 * "Pesos").
 *
 * <p>Purpose: give the routing step its edge weight (the spec's
 * {@code EdgeW(n, m)}): one cost per direct neighbour, derived from
 * measured RTT samples. The cost is the smoothed one-way latency in
 * MICROSECONDS (RTT/2) — strictly monotone in the measured latency, so on
 * CORE (where link delays are exact, in µs) any difference between two
 * routes shows up as a difference in path cost and the best route is
 * unambiguous.</p>
 *
 * <p>Invariants: the cost is a positive integer (never 0, never absent)
 * — matching the spec's positive-weight assumption; the spec's finite
 * WeightRange {1,2,3} stays the abstract model, the code refines it with
 * the full microsecond resolution.</p>
 *
 * <p>Failure modes: no samples yet yields the default cost (the honest
 * "unknown"); a dead neighbour's cost is irrelevant (only alive
 * neighbours are consulted) and resets on reconnect.</p>
 */
public interface LinkCostService {

    /**
     * Purpose: the current cost of the link to a direct neighbour.
     *
     * @param neighbourId a declared neighbour of this node
     * @return the smoothed one-way latency in microseconds, at least 1
     */
    int weight(int neighbourId);

    /**
     * Purpose: the smoothed RTT for evidence logs (raw measurement, not the
     * cost).
     *
     * @return smoothed RTT microseconds, or -1 if no sample was ever taken
     */
    long smoothedLatencyMicros(int neighbourId);
}
