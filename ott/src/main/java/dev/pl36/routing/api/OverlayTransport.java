package dev.pl36.routing.api;

/**
 * The overlay transport seam: how a RoutingNode reaches its neighbours —
 * the in-JVM fake in tests, the real TCP control links in production.
 *
 * <p>Purpose: decouple the routing layer from delivery entirely (the
 * spec abstracts the channel away — see spec.tla, header "Mensagens"), so
 * the same RoutingNode code runs on FakeTransport (deterministic, with
 * fault policies) and on the real TcpControlMessenger wiring later.
 * Connection signals (HELLO/GOODBYE) are reliable; message delivery
 * follows whatever the implementation guarantees — the routing layer
 * tolerates loss, reordering and duplication by design.</p>
 *
 * <p>Invariants: one receiver per node id; a send to an unregistered node
 * vanishes (a crashed process is silent).</p>
 *
 * <p>Failure modes: implementation-specific; the routing layer assumes
 * only that adverts keep arriving eventually (periodic state transfer).</p>
 */
public interface OverlayTransport {

    /** What a node receives from the transport. */
    interface Receiver {
        void onMessage(int fromNodeId, Object message);
    }

    /**
     * Purpose: make this node's process reachable (up).
     */
    void register(int nodeId, Receiver receiver);

    /**
     * Purpose: make this node unreachable (process died) — sends to and
     * from it stop.
     */
    void unregister(int nodeId);

    /**
     * Purpose: whether a node's process is currently reachable.
     */
    boolean isRegistered(int nodeId);

    /**
     * Purpose: connect two reachable nodes — both hear the other
     * (bidirectional HELLO handshake).
     */
    void hello(int fromNodeId, int toNodeId);

    /**
     * Purpose: graceful leave — the neighbour hears GOODBYE instantly.
     */
    void goodbye(int fromNodeId, int toNodeId);

    /**
     * Purpose: send one message to a node.
     */
    void send(int fromNodeId, int toNodeId, Object message);
}
