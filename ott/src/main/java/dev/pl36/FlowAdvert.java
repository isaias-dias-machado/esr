package dev.pl36;

import java.util.Map;

/**
 * One node's full current belief of which server owns which flow — the
 * state-transfer advertisement of the flow layer: the in-JVM shape of a
 * {@link MessageType#ANNOUNCE} control message.
 *
 * <p>Purpose: carry the COMPLETE flow→owner map (never an incremental
 * update), so an advert is idempotent, needs no message id, and a loss or
 * a duplicate can only delay learning by one period, never corrupt it —
 * exactly the philosophy of the routing layer's RouteAdvert/NeighbourAdverts
 * pair. A node advertises its own flows plus the learned ones whose owner
 * it still has a live route to (see {@link FlowRegistry}), so a dead
 * server's flows vanish from the overlay's view within one repair cycle.</p>
 *
 * <p>Invariants: {@code flowToServer} is an immutable copy; keys are flow
 * ids (video file names), values are scenario server node ids. The EMPTY
 * map is valid and means "I currently know of no flows" — and it REPLACES
 * any earlier non-empty advert of the same neighbour (wholesale freshness,
 * the flow-layer counterpart of the routing "no route" advert).</p>
 *
 * <p>Failure modes: none at construction; receivers never trust the
 * content — owners that are not servers or not routable are filtered by
 * {@link FlowRegistry}'s merge rule.</p>
 */
public record FlowAdvert(Map<String, Integer> flowToServer) {

    public FlowAdvert {
        flowToServer = Map.copyOf(flowToServer);
    }
}
