package dev.pl36;

import dev.pl36.routing.FlowTable;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.api.NeighbourListener;
import dev.pl36.routing.api.OverlayTransport;
import dev.pl36.routing.api.Scheduler;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * One node's flow→server registry: the flows this node serves itself plus
 * what the overlay's ANNOUNCE advertisements taught it — the data plane's
 * first half (a client turns a flow NAME into an owner SERVER, and can then
 * use the routing table's per-server tree for it).
 *
 * <p>Purpose: every period, advertise the FULL current view to every alive
 * neighbour — state transfer exactly like the routing layer's ROUTE_ADVERT
 * round, no flood and no dedup ids. A neighbour's latest advert REPLACES
 * its previous one wholesale, and a neighbour's death clears its
 * contribution instantly (the liveness listener here does that). Two
 * rules keep the view truthful: a claim is trusted only from the
 * neighbour this node routes through towards the claimed owner
 * (reverse-path — echoes and sideways claims die), and no routability
 * means no claim (a dead server's flows vanish once the verified routing
 * machinery clears the routes to it).</p>
 *
 * <p>Invariants: all state is mutated under this object's monitor (the
 * messenger's threads deliver adverts, the scheduler thread advertises);
 * the merged view is deterministic — a node's OWN flows always win over
 * learned claims (it trusts what it serves), and a conflict between two
 * learned owners resolves by the route metric chain: LOWEST-COST route
 * first (per the assignment's metric-driven route construction), then the
 * SHORTER path (fewer hops), and only on a full tie the smallest server
 * id, so the view stays deterministic. Only flows whose owner the local
 * routing table can still route to appear in the view.</p>
 *
 * <p>Failure modes: a lost or duplicated advert only delays learning by
 * one period; a malformed FlowAdvert never reaches this registry (the
 * transport adapter decodes or throws before delivering); a stopped
 * registry answers queries from its last known state but advertises
 * nothing.</p>
 */
public final class FlowRegistry {

    private final int selfId;
    private final OverlayTransport transport;
    private final Scheduler scheduler;
    private final FlowTable table;
    private final LivenessService liveness;
    private final long periodMillis;
    private final Map<Integer, Map<String, Integer>> neighbourViews = new HashMap<>();
    private Set<String> ownFlowIds;
    private Scheduler.TaskHandle tickHandle;

    /**
     * @param selfId       the node this process represents
     * @param ownFlows     the flow ids this node serves (server mode; empty
     *                     for relays and clients), replaceable later via
     *                     {@link #replaceOwnFlows}
     * @param transport    the overlay transport seam (fake in tests, the
     *                     TCP adapter in production)
     * @param scheduler    the time seam (drives the periodic advertise)
     * @param table        the routing table, for the routability filter
     * @param liveness     the failure-detection seam, for the alive
     *                     neighbour set and down events
     * @param periodMillis the advertise period — deliberately the routing
     *                     period: one overlay heartbeat, one state round
     */
    public FlowRegistry(int selfId, Set<String> ownFlows, OverlayTransport transport, Scheduler scheduler,
                        FlowTable table, LivenessService liveness, long periodMillis) {
        this.selfId = selfId;
        this.ownFlowIds = Set.copyOf(ownFlows);
        this.transport = transport;
        this.scheduler = scheduler;
        this.table = table;
        this.liveness = liveness;
        this.periodMillis = periodMillis;
    }

    /**
     * Purpose: begin advertising — register the liveness listener (a dead
     * neighbour's contribution clears instantly) and schedule the periodic
     * full-view advert (first advert after one period, like the routing
     * node's tick).
     */
    public synchronized void start() {
        liveness.addListener(new NeighbourListener() {
            @Override
            public void onNeighbourUp(int neighbourId) {
                // nothing to do: the neighbour's own next advert restocks it
            }

            @Override
            public void onNeighbourDown(int neighbourId, Reason reason) {
                clearNeighbourView(neighbourId);
            }
        });
        tickHandle = scheduler.scheduleAtFixedRate(periodMillis, this::advertiseView);
    }

    /**
     * Purpose: stop advertising (the queries still answer from the last
     * known state) — the shutdown-hook counterpart of {@link #start()}.
     */
    public synchronized void stop() {
        if (tickHandle != null) {
            tickHandle.cancel();
        }
    }

    /**
     * Purpose: the receiver of RoutingNode's flow-layer pass-through —
     * store a neighbour's latest advert wholesale, replacing its previous
     * one (freshness erases, like the routing no-route advert).
     */
    public synchronized void onFlowMessage(int fromNeighbour, Object message) {
        if (message instanceof FlowAdvert advert) {
            neighbourViews.put(fromNeighbour, new HashMap<>(advert.flowToServer()));
        }
    }

    /**
     * Purpose: replace the served flow set (server mode re-announces the
     * new set at the next tick; a retired flow erases everywhere through
     * wholesale replacement).
     */
    public synchronized void replaceOwnFlows(Set<String> newOwnFlows) {
        ownFlowIds = Set.copyOf(newOwnFlows);
    }

    /**
     * Purpose: the flows this node serves itself.
     */
    public synchronized Set<String> ownFlows() {
        return Set.copyOf(ownFlowIds);
    }

    /**
     * Purpose: the merged view this node advertises and answers from —
     * own flows (owner = self) plus learned claims accepted by the
     * REVERSE-PATH rule: a claim (flow → owner) is trusted only from the
     * neighbour this node currently routes THROUGH towards that owner
     * (the same rule the routing layer's destinationsFor applies). The
     * rule is what kills echo loops: a stale claim re-advertised by a
     * downstream neighbour arrives sideways and is ignored, so a retired
     * flow cannot circulate forever.
     */
    public synchronized Map<String, Integer> currentView() {
        Map<String, Integer> merged = new TreeMap<>();
        for (Map.Entry<Integer, Map<String, Integer>> neighbourView : neighbourViews.entrySet()) {
            int neighbour = neighbourView.getKey();
            for (Map.Entry<String, Integer> claim : neighbourView.getValue().entrySet()) {
                if (acceptsClaimFrom(neighbour, claim.getValue())) {
                    merged.merge(claim.getKey(), claim.getValue(), this::nearestOwner);
                }
            }
        }
        for (String flow : ownFlowIds) {
            merged.put(flow, selfId); // own claims always win over learned ones
        }
        return merged;
    }

    /**
     * Purpose: which server owns a flow, per this node's current view —
     * the question a client asks before it can pick a routing-tree.
     */
    public synchronized Optional<Integer> serverOf(String flowId) {
        return Optional.ofNullable(currentView().get(flowId));
    }

    private synchronized void advertiseView() {
        Map<String, Integer> view = currentView();
        for (int neighbour : liveness.aliveNeighbours()) {
            transport.send(selfId, neighbour, new FlowAdvert(view));
        }
    }

    private synchronized void clearNeighbourView(int neighbourId) {
        neighbourViews.remove(neighbourId);
    }

    /**
     * Purpose: the reverse-path acceptance test — a claim about
     * {@code owner} is trusted only from the neighbour that is currently
     * this node's next hop TOWARDS that owner. A route must exist, and the
     * claim must not arrive sideways or from downstream (echoes).
     */
    private boolean acceptsClaimFrom(int neighbour, int owner) {
        return table.route(owner)
                .filter(route -> route.path().size() > 1 && route.path().get(1) == neighbour)
                .isPresent();
    }

    /**
     * Purpose: conflict resolution between two learned owners of the same
     * flow — the metric chain decides: the owner reachable at the LOWEST
     * route cost wins; on an exact cost tie the SHORTER path (fewer hops)
     * wins; only on a full tie the smaller id, so every node computes the
     * same view deterministically. An owner with no route loses.
     */
    private int nearestOwner(int learnedOwner, int otherLearnedOwner) {
        long costA = routeCostMicros(learnedOwner);
        long costB = routeCostMicros(otherLearnedOwner);
        if (costA != costB) {
            return costA < costB ? learnedOwner : otherLearnedOwner;
        }
        int lengthA = routeLength(learnedOwner);
        int lengthB = routeLength(otherLearnedOwner);
        if (lengthA != lengthB) {
            return lengthA < lengthB ? learnedOwner : otherLearnedOwner;
        }
        return Math.min(learnedOwner, otherLearnedOwner);
    }

    private long routeCostMicros(int server) {
        return table.route(server).map(route -> route.cost()).orElse(Long.MAX_VALUE);
    }

    private int routeLength(int server) {
        return table.route(server).map(route -> route.path().size()).orElse(Integer.MAX_VALUE);
    }
}
