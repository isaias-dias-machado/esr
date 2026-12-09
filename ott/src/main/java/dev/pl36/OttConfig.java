package dev.pl36;

import dev.pl36.net.MessengerConfig;
import dev.pl36.routing.RoutingConfig;

/**
 * Every timer of the OTT program in one immutable value, read once from
 * the {@code OTT_*} environment variables at startup — the single place
 * that touches the environment, so every package below stays testable
 * without it (they only see plain config values through constructors).
 *
 * <p>Purpose: hold the composition of the routing timers
 * ({@link RoutingConfig}), the TCP-messenger timers
 * ({@link MessengerConfig}), the routing-tree log period, the flow-layer
 * interest timeout and the default frame rate (the {@code --fps} flag
 * still wins over the env var). The full list, with defaults, is printed
 * by the CLI help ({@code ott} with no/bad arguments).</p>
 *
 * <p>Invariants: an unset or empty variable means the default; a set
 * variable must parse (positive milliseconds/integer, or a strictly
 * fractional alpha for the EWMA) or startup fails with a message naming
 * the variable. Validity of each value is enforced by the config records
 * themselves.</p>
 *
 * <p>Failure modes: a malformed value fails fast at startup with
 * IllegalArgumentException — never a silent fallback.</p>
 */
public record OttConfig(RoutingConfig routing,
                        MessengerConfig messenger,
                        long treeLogPeriodMillis,
                        long flowInterestTimeoutMillis,
                        int framesPerSecond) {

    /** Default tree-log period: how often node modes snapshot the routing trees. */
    public static final long DEFAULT_TREE_LOG_PERIOD_MILLIS = 1_000;

    /**
     * Default interest timeout: how long a per-flow entry lives without a
     * client refresh before the sweep removes it — comfortably above the
     * liveness timeout (2000 ms), so a healing partition re-establishes
     * interest before the sweep could confuse it with a dead one.
     */
    public static final long DEFAULT_FLOW_INTEREST_TIMEOUT_MILLIS = 3_000;

    /** Default frame rate of the streamed videos (the ProgEx value). */
    public static final int DEFAULT_FPS = 10;

    /**
     * Purpose: read every {@code OTT_*} environment variable, falling back
     * to the built-in defaults for the unset ones.
     *
     * @throws IllegalArgumentException naming the variable when a set value
     *                                  does not parse, or any record rejects
     *                                  its values
     */
    public static OttConfig fromEnvironment() {
        return new OttConfig(
                new RoutingConfig(
                        envMillis("OTT_ROUTING_PERIOD_MILLIS", RoutingConfig.DEFAULTS.routingPeriodMillis()),
                        envMillis("OTT_LIVENESS_TIMEOUT_MILLIS", RoutingConfig.DEFAULTS.livenessTimeoutMillis()),
                        envMillis("OTT_LIVENESS_SWEEP_MILLIS", RoutingConfig.DEFAULTS.livenessSweepPeriodMillis()),
                        envDouble("OTT_LATENCY_EWMA_ALPHA", RoutingConfig.DEFAULTS.latencyEwmaAlpha()),
                        envMillis("OTT_LATENCY_LOW_THRESHOLD_MILLIS", RoutingConfig.DEFAULTS.latencyLowThresholdMillis()),
                        envMillis("OTT_LATENCY_HIGH_THRESHOLD_MILLIS", RoutingConfig.DEFAULTS.latencyHighThresholdMillis())),
                new MessengerConfig(
                        envMillis("OTT_CONNECT_TIMEOUT_MILLIS", MessengerConfig.DEFAULTS.connectTimeoutMillis()),
                        envMillis("OTT_REDIAL_DELAY_MILLIS", MessengerConfig.DEFAULTS.redialDelayMillis()),
                        envMillis("OTT_HANDSHAKE_TIMEOUT_MILLIS", MessengerConfig.DEFAULTS.handshakeTimeoutMillis()),
                        envMillis("OTT_GOODBYE_FLUSH_MILLIS", MessengerConfig.DEFAULTS.goodbyeFlushMillis())),
                envMillis("OTT_TREE_LOG_PERIOD_MILLIS", DEFAULT_TREE_LOG_PERIOD_MILLIS),
                envMillis("OTT_FLOW_INTEREST_TIMEOUT_MILLIS", DEFAULT_FLOW_INTEREST_TIMEOUT_MILLIS),
                (int) envMillis("OTT_FPS", DEFAULT_FPS));
    }

    /**
     * Purpose: one positive-integer env variable, or the default when unset
     * or empty.
     *
     * @throws IllegalArgumentException naming the variable on a non-positive
     *                                  or non-integer value
     */
    private static long envMillis(String variable, long defaultValue) {
        String raw = System.getenv(variable);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            long value = Long.parseLong(raw.trim());
            if (value <= 0) {
                throw new NumberFormatException("not positive");
            }
            return value;
        } catch (NumberFormatException cause) {
            throw new IllegalArgumentException(
                    variable + " must be a positive integer, got: " + raw, cause);
        }
    }

    /**
     * Purpose: one decimal env variable, or the default when unset or empty.
     *
     * @throws IllegalArgumentException naming the variable on a non-decimal value
     */
    private static double envDouble(String variable, double defaultValue) {
        String raw = System.getenv(variable);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException cause) {
            throw new IllegalArgumentException(
                    variable + " must be a decimal number, got: " + raw, cause);
        }
    }
}
