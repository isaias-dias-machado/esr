package dev.pl36.routing;

/**
 * The connection-level signals of the in-JVM overlay transport — the
 * control-plane events that are NOT subject to message loss (a TCP
 * connection event is not a datagram; the FakeTransport delivers them
 * reliably).
 *
 * <p>Purpose: let RoutingNode react to HELLO (neighbour up — the spec's
 * JoinNode) and GOODBYE (graceful leave, instant down) the same way the
 * real TcpControlMessenger handshake does. On the wire these map to the
 * existing MessageType.HELLO / GOODBYE.</p>
 *
 * <p>Invariants: two values, no state.</p>
 */
public enum OverlaySignal {
    /** A neighbour connection is established (HELLO handshake done). */
    HELLO,
    /** A neighbour is leaving gracefully and said so. */
    GOODBYE
}
