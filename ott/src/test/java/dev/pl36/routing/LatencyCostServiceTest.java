package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Purpose: G5 of docs/routing-test-plan.md — the weight seam: default
 * bucket before the first sample, the hysteresis band keeps the previous
 * bucket in both directions, an outlier cannot flip a bucket (EWMA
 * damping), RTT/2 is the bucketed quantity, and a reconnect resets to
 * fresh. Sample bursts (10 rounds) settle the EWMA within ~3% of the
 * target, safely inside or outside the thresholds.
 */
class LatencyCostServiceTest {

    private static final int NEIGHBOUR = 2;

    @Test
    void defaultBucketUntilFirstSample() {
        LatencyCostService costs = new LatencyCostService();

        assertEquals(LatencyCostService.DEFAULT_BUCKET, costs.weight(NEIGHBOUR));
        assertEquals(-1, costs.smoothedLatencyMillis(NEIGHBOUR));
    }

    @Test
    void lowRttYieldsBucketOne() {
        LatencyCostService costs = new LatencyCostService();
        for (int i = 0; i < 10; i++) {
            costs.noteRttSample(NEIGHBOUR, 40); // one-way ~20ms
        }
        assertEquals(1, costs.weight(NEIGHBOUR));
    }

    @Test
    void rttOfTwoHundredMillisIsBucketThree() {
        LatencyCostService costs = new LatencyCostService();

        costs.noteRttSample(NEIGHBOUR, 200); // one-way 100ms: the EdgeFault crossing

        assertEquals(LatencyCostService.MAX_WEIGHT, costs.weight(NEIGHBOUR));
    }

    @Test
    void hysteresisBandKeepsThePreviousBucket() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 40);                    // bucket 1
        assertEquals(1, costs.weight(NEIGHBOUR));

        settle(costs, 120);                   // one-way ~60ms: inside the band
        assertEquals(1, costs.weight(NEIGHBOUR), "in-band samples must not move bucket 1");

        settle(costs, 300);                   // one-way ~150ms: above the high threshold
        assertEquals(3, costs.weight(NEIGHBOUR));

        settle(costs, 120);                   // back into the band from above
        assertEquals(3, costs.weight(NEIGHBOUR), "in-band samples must not move bucket 3");
    }

    @Test
    void oneOutlierCannotFlipTheBucket() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 40);
        assertEquals(1, costs.weight(NEIGHBOUR));

        costs.noteRttSample(NEIGHBOUR, 500);  // single jitter spike, EWMA-damped

        assertEquals(1, costs.weight(NEIGHBOUR), "the EWMA damps a single outlier");
    }

    @Test
    void resetReturnsToFresh() {
        LatencyCostService costs = new LatencyCostService();
        settle(costs, 300);
        assertEquals(3, costs.weight(NEIGHBOUR));

        costs.reset(NEIGHBOUR);

        assertEquals(LatencyCostService.DEFAULT_BUCKET, costs.weight(NEIGHBOUR));
        assertEquals(-1, costs.smoothedLatencyMillis(NEIGHBOUR));
    }

    /** Feed enough identical samples for the EWMA to settle near the value. */
    private static void settle(LatencyCostService costs, long rttMillis) {
        for (int i = 0; i < 10; i++) {
            costs.noteRttSample(NEIGHBOUR, rttMillis);
        }
    }
}
