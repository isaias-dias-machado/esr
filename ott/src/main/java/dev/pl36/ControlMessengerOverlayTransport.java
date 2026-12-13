package dev.pl36;

import dev.pl36.net.ControlMessage;
import dev.pl36.net.MessageType;
import dev.pl36.net.api.ControlMessenger;
import dev.pl36.net.api.ControlMessengerListener;
import dev.pl36.routing.LatencyCostService;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.RouteAdvert;
import dev.pl36.routing.api.OverlayTransport;

/**
 * The production OverlayTransport: the routing brain's messages over the
 * real TCP control channel — the adapter between routing and net, living
 * at the composition root so neither package imports the other.
 *
 * <p>Purpose: speak OverlayTransport on one side and ControlMessenger on
 * the other. ROUTE_ADVERTs are encoded by {@link RouteAdvertCodec} with the
 * sender's probe timestamp piggybacked; the receiver echoes the probe
 * IMMEDIATELY as a KEEPALIVE_ACK, and the echo feeds the sender's
 * {@link LatencyCostService} as an RTT sample (own clock only). Every
 * inbound message and connectivity event refreshes the
 * {@link LivenessService}; connection down (GOODBYE or EOF — the messenger
 * does not distinguish them) maps to CONNECTION_LOST, which is instant
 * detection either way. ANNOUNCE payloads decode to {@link FlowAdvert}s
 * the same way; every other non-routing control message (WANT_FLOW, ...)
 * passes straight through to the receiver, so the flow
 * layer shares this channel.</p>
 *
 * <p>Invariants: one adapter per node process; bind() precedes messenger
 * events (Main wires it that way); connection establishment, handshake and
 * redial are the messenger's own job, so hello()/goodbye() are deliberate
 * no-ops and unregister() closes the messenger, which broadcasts GOODBYE.
 * Callbacks arrive on the messenger's threads; every seam they touch is
 * synchronized.</p>
 *
 * <p>Failure modes: sends to a down link throw IllegalStateException from
 * the messenger (fail fast); events before bind() are dropped; a malformed
 * advert payload throws IllegalArgumentException at decode.</p>
 */
public final class ControlMessengerOverlayTransport implements OverlayTransport, ControlMessengerListener {

    private final int selfId;
    private final ControlMessenger messenger;
    private LivenessService liveness;
    private LatencyCostService costs;
    private Receiver receiver;

    /**
     * @param selfId    the node this process represents
     * @param messenger the started-later TCP control messenger
     */
    public ControlMessengerOverlayTransport(int selfId, ControlMessenger messenger) {
        this.selfId = selfId;
        this.messenger = messenger;
        messenger.setListener(this);
    }

    /**
     * Purpose: hand over the node's seams — Main calls this after
     * constructing the RoutingNode, before the messenger starts.
     */
    public void bind(LivenessService liveness, LatencyCostService costs) {
        this.liveness = liveness;
        this.costs = costs;
    }

    /** {@inheritDoc} — registers THIS node's receiver (from RoutingNode.start()). */
    @Override
    public void register(int nodeId, Receiver receiver) {
        if (nodeId == selfId) {
            this.receiver = receiver;
        }
    }

    /** {@inheritDoc} — closes the messenger: GOODBYE to every neighbour. */
    @Override
    public void unregister(int nodeId) {
        if (nodeId == selfId) {
            messenger.close();
        }
    }

    /** {@inheritDoc} — only this node's own process is knowably up. */
    @Override
    public boolean isRegistered(int nodeId) {
        return nodeId == selfId;
    }

    /** {@inheritDoc} — the messenger handshakes and redials by itself. */
    @Override
    public void hello(int fromNodeId, int toNodeId) {
        // no-op by design (see class javadoc)
    }

    /** {@inheritDoc} — the messenger's close() broadcasts GOODBYE. */
    @Override
    public void goodbye(int fromNodeId, int toNodeId) {
        // no-op by design (see class javadoc)
    }

    /** {@inheritDoc} — encodes RouteAdverts, FlowAdverts and the activation
     *  records; OverlaySignals never travel this way. */
    @Override
    public void send(int fromNodeId, int toNodeId, Object message) {
        if (message instanceof RouteAdvert advert) {
            messenger.send(toNodeId, new ControlMessage(
                    MessageType.ROUTE_ADVERT, 0, null,
                    RouteAdvertCodec.encode(advert, System.nanoTime())));
        } else if (message instanceof FlowAdvert advert) {
            messenger.send(toNodeId, new ControlMessage(
                    MessageType.ANNOUNCE, 0, null, FlowAdvertCodec.encode(advert)));
        } else if (message instanceof WantFlow want) {
            messenger.send(toNodeId, new ControlMessage(
                    MessageType.WANT_FLOW, 0, want.flowId(), ""));
        } else if (message instanceof LeaveFlow leave) {
            messenger.send(toNodeId, new ControlMessage(
                    MessageType.LEAVE_FLOW, 0, leave.flowId(), ""));
        }
    }

    /** {@inheritDoc} */
    @Override
    public void onMessage(int fromNodeId, ControlMessage message) {
        switch (message.type()) {
            case ROUTE_ADVERT -> {
                RouteAdvertCodec.Wire wire = RouteAdvertCodec.decode(message.payload());
                // Echo the probe IMMEDIATELY — the RTT measurement depends on it.
                messenger.send(fromNodeId, new ControlMessage(
                        MessageType.KEEPALIVE_ACK, 0, null,
                        String.valueOf(wire.probeNanos())));
                noteHeard(fromNodeId);
                if (receiver != null) {
                    receiver.onMessage(fromNodeId,
                            new RouteAdvert(wire.server(), wire.path(), wire.cost()));
                }
            }
            case ANNOUNCE -> {
                noteHeard(fromNodeId);
                if (receiver != null) {
                    receiver.onMessage(fromNodeId, FlowAdvertCodec.decode(message.payload()));
                }
            }
            case WANT_FLOW -> {
                noteHeard(fromNodeId);
                if (receiver != null && message.flowId() != null) {
                    receiver.onMessage(fromNodeId, new WantFlow(message.flowId()));
                }
            }
            case LEAVE_FLOW -> {
                noteHeard(fromNodeId);
                if (receiver != null && message.flowId() != null) {
                    receiver.onMessage(fromNodeId, new LeaveFlow(message.flowId()));
                }
            }
            case KEEPALIVE_ACK -> {
                noteHeard(fromNodeId);
                long rttNanos = System.nanoTime() - Long.parseLong(message.payload());
                if (costs != null) {
                    // keep microsecond resolution: CORE link delays are configured in µs
                    costs.noteRttSample(fromNodeId, Math.round(rttNanos / 1_000.0));
                }
            }
            default -> {
                noteHeard(fromNodeId);
                if (receiver != null) {
                    receiver.onMessage(fromNodeId, message); // pass through for the flow layer
                }
            }
        }
    }

    /** {@inheritDoc} — a neighbour connection came up: liveness refresh. */
    @Override
    public void onNeighborUp(int nodeId) {
        noteHeard(nodeId);
    }

    /** {@inheritDoc} — GOODBYE or EOF: instant down (the messenger does not distinguish). */
    @Override
    public void onNeighborDown(int nodeId) {
        if (liveness != null) {
            liveness.noteConnectionLost(nodeId);
        }
    }

    private void noteHeard(int nodeId) {
        if (liveness != null) {
            liveness.noteHeard(nodeId);
        }
    }
}
