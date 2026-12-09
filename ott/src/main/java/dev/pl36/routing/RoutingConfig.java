package dev.pl36.routing;

/**
 * Every timer of one routing node in one immutable value — the knobs the
 * deployment tunes per environment (all read from {@code OTT_*} env vars
 * by the composition root, never from inside this package, so the routing
 * brain stays testable without touching the environment).
 *
 * <p>Purpose: carry the six routing timers that {@link RoutingNode} needs
 * to build its {@link LivenessService} and {@link LatencyCostService}: the
 * LearnPath/advertise period (which is also the RTT probe rate — probes
 * piggyback on adverts), the neighbour-timeout and its sweep period, and
 * the latency-to-cost mapping (EWMA smoothing and the two one-way
 * thresholds).</p>
 *
 * <p>Invariants: every period is positive; the EWMA alpha is strictly
 * between 0 and 1; the low threshold is at or below the high one. The
 * constructor rejects anything else with IllegalArgumentException.</p>
 *
 * <p>Failure modes: none at runtime — this is a plain value object; bad
 * values fail fast at construction.</p>
 */
public record RoutingConfig(long routingPeriodMillis,
                             long livenessTimeoutMillis,
                             long livenessSweepPeriodMillis,
                             double latencyEwmaAlpha,
                             long latencyLowThresholdMillis,
                             long latencyHighThresholdMillis) {

    /** The built-in defaults, one per component constant (the single source of truth). */
    public static final RoutingConfig DEFAULTS = new RoutingConfig(
            RoutingNode.DEFAULT_PERIOD_MILLIS,
            LivenessService.DEFAULT_TIMEOUT_MILLIS,
            LivenessService.DEFAULT_SWEEP_PERIOD_MILLIS,
            LatencyCostService.DEFAULT_EWMA_ALPHA,
            LatencyCostService.DEFAULT_LOW_THRESHOLD_MILLIS,
            LatencyCostService.DEFAULT_HIGH_THRESHOLD_MILLIS);

    /**
     * Purpose: validate the knobs at construction time.
     *
     * @throws IllegalArgumentException on a non-positive period, an alpha
     *                                  outside (0, 1) or a low threshold
     *                                  above the high one
     */
    public RoutingConfig {
        requirePositive(routingPeriodMillis, "routing period");
        requirePositive(livenessTimeoutMillis, "liveness timeout");
        requirePositive(livenessSweepPeriodMillis, "liveness sweep period");
        requirePositive(latencyLowThresholdMillis, "latency low threshold");
        requirePositive(latencyHighThresholdMillis, "latency high threshold");
        if (latencyLowThresholdMillis > latencyHighThresholdMillis) {
            throw new IllegalArgumentException(
                    "latency low threshold must not exceed the high one: "
                            + latencyLowThresholdMillis + " > " + latencyHighThresholdMillis);
        }
        if (latencyEwmaAlpha <= 0.0 || latencyEwmaAlpha >= 1.0) {
            throw new IllegalArgumentException(
                    "latency EWMA alpha must be strictly between 0 and 1, got: " + latencyEwmaAlpha);
        }
    }

    private static void requirePositive(long value, String what) {
        if (value <= 0) {
            throw new IllegalArgumentException(what + " must be positive, got: " + value);
        }
    }
}
