package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Purpose: G5 of docs/routing-test-plan.md — the weight seam: default
 * cost before the first sample, the cost is the smoothed ONE-WAY latency
 * in microseconds (RTT/2), strictly monotone so every microsecond of
 * difference changes the cost (the CORE-demo sensitivity — no coarse
 * buckets), clamped to a minimum of 1, an outlier is damped by the EWMA
 * (it moves the cost by alpha's share of the spike, not the whole spike),
 * and a reconnect resets to fresh. Bursts of 40 samples settle the EWMA
 * to within ~1 µs of the target.
 */
class LatencyCostServiceTest {

    private static final int NEIGHBOUR = 2;

    @Test
    void defaultCostUntilFirstSample() {
        LatencyCostService costs = new LatencyCostService();

        assertEquals(LatencyCostService.DEFAULT_COST_MICROS, costs.weight(NEIGHBOUR));
        assertEquals(-1, costs.smoothedLatencyMicros(NEIGHBOUR));
    }

    @Test
    void customDefaultCostUntilFirstSample() {
        LatencyCostService costs = new LatencyCostService(0.5, 5_000);

        assertEquals(5_000, costs.weight(NEIGHBOUR));
    }

    @Test
    void costIsTheOneWayLatencyInMicros() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 20_000); // RTT 20 ms -> one-way 10 ms = 10_000 µs

        assertEquals(10_000, costs.weight(NEIGHBOUR));
        assertEquals(20_000, costs.smoothedLatencyMicros(NEIGHBOUR));
    }

    @Test
    void everyMicrosecondOfDifferenceChangesTheCost() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 20_000);
        assertEquals(10_000, costs.weight(NEIGHBOUR));

        settle(costs, 20_002); // +2 µs RTT = +1 µs one-way

        assertEquals(10_001, costs.weight(NEIGHBOUR),
                "a 1 µs one-way change must move the cost — no coarse buckets");
    }

    @Test
    void tinyRttClampsToTheMinimumCost() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 0);

        assertEquals(LatencyCostService.MIN_COST_MICROS, costs.weight(NEIGHBOUR));
    }

    @Test
    void oneOutlierMovesTheCostOnlyByItsEwmaShare() {
        LatencyCostService costs = new LatencyCostService(); // alpha 0.3
        settle(costs, 20_000);
        assertEquals(10_000, costs.weight(NEIGHBOUR));

        costs.noteRttSample(NEIGHBOUR, 500_000); // single spike; raw one-way would be 250_000

        // smoothed = 0.7*20_000 + 0.3*500_000 = 164_000 -> one-way 82_000
        assertEquals(82_000, costs.weight(NEIGHBOUR),
                "the EWMA damps a single outlier to its alpha share of the spike");
    }

    @Test
    void resetReturnsToFresh() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 300_000);
        assertEquals(150_000, costs.weight(NEIGHBOUR));

        costs.reset(NEIGHBOUR);

        assertEquals(LatencyCostService.DEFAULT_COST_MICROS, costs.weight(NEIGHBOUR));
        assertEquals(-1, costs.smoothedLatencyMicros(NEIGHBOUR));
    }

    /** Feed enough identical samples for the EWMA to settle within ~1 µs. */
    private static void settle(LatencyCostService costs, long rttMicros) {
        for (int i = 0; i < 40; i++) {
            costs.noteRttSample(NEIGHBOUR, rttMicros);
        }
    }
}
