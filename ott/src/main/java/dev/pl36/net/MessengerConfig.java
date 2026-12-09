package dev.pl36.net;

/**
 * Every timer of the TCP control messenger in one immutable value — the
 * knobs the deployment tunes per environment (read from {@code OTT_*} env
 * vars by the composition root, never from inside this package, so the
 * messenger stays testable without touching the environment).
 *
 * <p>Purpose: carry the four connection-lifecycle timers of
 * {@link TcpControlMessenger}: how long one dial attempt may take
 * (connect timeout), the pause between dial attempts and after a loss
 * (redial delay), how long a peer may take to complete the HELLO
 * handshake, and how long close() waits for the GOODBYEs to leave
 * (goodbye flush).</p>
 *
 * <p>Invariants: every value is positive. The constructor rejects
 * anything else with IllegalArgumentException.</p>
 *
 * <p>Failure modes: none at runtime — this is a plain value object; bad
 * values fail fast at construction.</p>
 */
public record MessengerConfig(long connectTimeoutMillis,
                              long redialDelayMillis,
                              long handshakeTimeoutMillis,
                              long goodbyeFlushMillis) {

    /** The built-in defaults, one per component constant (the single source of truth). */
    public static final MessengerConfig DEFAULTS = new MessengerConfig(
            TcpControlMessenger.CONNECT_TIMEOUT_MILLIS,
            TcpControlMessenger.REDIAL_DELAY_MILLIS,
            TcpControlMessenger.HANDSHAKE_TIMEOUT_MILLIS,
            TcpControlMessenger.GOODBYE_FLUSH_MILLIS);

    /**
     * Purpose: validate the timers at construction time.
     *
     * @throws IllegalArgumentException on any non-positive value
     */
    public MessengerConfig {
        requirePositive(connectTimeoutMillis, "connect timeout");
        requirePositive(redialDelayMillis, "redial delay");
        requirePositive(handshakeTimeoutMillis, "handshake timeout");
        requirePositive(goodbyeFlushMillis, "goodbye flush");
    }

    private static void requirePositive(long value, String what) {
        if (value <= 0) {
            throw new IllegalArgumentException(what + " must be positive, got: " + value);
        }
    }
}
