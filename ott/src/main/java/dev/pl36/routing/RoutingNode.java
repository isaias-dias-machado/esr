package dev.pl36.routing;

import dev.pl36.routing.api.NeighbourListener;
import dev.pl36.routing.api.OverlayTransport;
import dev.pl36.routing.api.Scheduler;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * One overlay node's routing brain: the periodic LearnPath + the
 * advertisement loop, wired to the liveness and weight seams — the
 * executable form of tlaplus/spec.tla's algorithm.
 *
 * <p>Purpose: on every period (the spec's Fairness) recompute the best
 * route to every known server from the neighbours' latest adverts and
 * REPLACE the stored ones (never min with old); then advertise the full
 * current table to every alive neighbour. Recomputes also fire on advert
 * receipt and on neighbour down (event-driven speedups — the tick is the
 * guarantee). Known servers are the static scenario set (the spec's
 * BlackNodes constant): every node always advertises every server, even
 * as "no route" — that is what kills stale routes after a death.</p>
 *
 * <p>Invariants: all routing state is mutated on the scheduler thread
 * only; a crashed node (crash()) stops acting entirely (silent — the
 * spec's KillNode) and a gracefully stopped one says GOODBYE first
 * (instant detection, stronger than the spec); a restarted node is a
 * fresh instance (JoinNode loses memory).</p>
 *
 * <p>Failure modes: a lost or duplicated advert only delays or no-ops
 * learning (state transfer, idempotent); a node that dies mid-flight is
 * silent until its neighbours time it out.</p>
 */
public final class RoutingNode {

    /** The flood/heartbeat period: one recompute + advert round (Fairness). */
    public static final long DEFAULT_PERIOD_MILLIS = 500;

    private final int selfId;
    private final Topology topology;
    private final OverlayTransport transport;
    private final Scheduler scheduler;
    private final long periodMillis;
    private final FlowTable table;
    private final NeighbourAdverts adverts = new NeighbourAdverts();
    private final LivenessService liveness;
    private final LatencyCostService costs;
    private final Set<Integer> knownServers;
    private Scheduler.TaskHandle tickHandle;
    private BiConsumer<Integer, Object> flowLayerListener;
    private boolean running;

    public RoutingNode(int selfId, Topology topology, OverlayTransport transport, Scheduler scheduler) {
        this(selfId, topology, transport, scheduler, RoutingConfig.DEFAULTS);
    }

    /**
     * @param selfId    the node this process represents
     * @param topology  the static overlay graph
     * @param transport the transport seam (fake in tests, TCP later)
     * @param scheduler the time seam
     * @param config    every timer of this node: the LearnPath/advertise
     *                  period and the liveness/latency service knobs
     */
    public RoutingNode(int selfId, Topology topology, OverlayTransport transport, Scheduler scheduler,
                       RoutingConfig config) {
        this.selfId = selfId;
        this.topology = topology;
        this.transport = transport;
        this.scheduler = scheduler;
        this.periodMillis = config.routingPeriodMillis();
        this.table = new FlowTable(selfId, topology);
        this.knownServers = Set.copyOf(topology.servers());
        this.liveness = new LivenessService(topology.neighboursOf(selfId),
                config.livenessTimeoutMillis(), config.livenessSweepPeriodMillis(), scheduler);
        this.costs = new LatencyCostService(config.latencyEwmaAlpha(),
                config.latencyLowThresholdMillis(), config.latencyHighThresholdMillis());
        this.liveness.addListener(new NeighbourListener() {
            @Override
            public void onNeighbourUp(int neighbourId) {
                costs.reset(neighbourId); // reconnect = fresh link measurements
            }

            @Override
            public void onNeighbourDown(int neighbourId, Reason reason) {
                adverts.clear(neighbourId); // rejoin = fresh adverts, never the stale ones
                recomputeAndInstall();
            }
        });
    }

    /**
     * Purpose: bring the process up — register, greet the neighbours that
     * are already up (the later starter wires both directions), install
     * the anchors, start the periodic LearnPath.
     */
    public synchronized void start() {
        running = true;
        transport.register(selfId, this::onMessage);
        for (int neighbour : topology.neighboursOf(selfId)) {
            if (transport.isRegistered(neighbour)) {
                transport.hello(selfId, neighbour);
            }
        }
        recomputeAndInstall(); // servers anchor <<self>> immediately (the spec's Init)
        tickHandle = scheduler.scheduleAtFixedRate(periodMillis, this::periodicTick);
    }

    /**
     * Purpose: abrupt death (the spec's KillNode): stop everything, say
     * nothing — neighbours time it out.
     */
    public synchronized void crash() {
        running = false;
        if (tickHandle != null) {
            tickHandle.cancel();
        }
        transport.unregister(selfId);
    }

    /**
     * Purpose: graceful stop: GOODBYE to every alive neighbour (instant
     * detection for them), then the same silence as crash.
     */
    public synchronized void stopGracefully() {
        for (int neighbour : liveness.aliveNeighbours()) {
            transport.goodbye(selfId, neighbour);
        }
        crash();
    }

    /**
     * Purpose: the recompute-and-replace step for every known server —
     * the spec's LearnPath applied per (node, server).
     */
    private synchronized void recomputeAndInstall() {
        for (int server : knownServers) {
            RouteComputer.compute(selfId, server, topology, liveness, costs, adverts)
                    .ifPresentOrElse(
                            route -> table.install(new RouteEntry(server, route.path(), route.cost())),
                            () -> {
                                if (server != selfId) {
                                    table.clear(server); // no candidates = no route (Infinity)
                                }
                            });
        }
    }

    private synchronized void periodicTick() {
        recomputeAndInstall();
        sendAdverts();
    }

    /**
     * Purpose: advertise the FULL current table (routes and no-routes) to
     * every alive neighbour — idempotent state transfer, no message ids.
     */
    private void sendAdverts() {
        for (int neighbour : liveness.aliveNeighbours()) {
            for (int server : knownServers) {
                RouteEntry entry = table.route(server).orElse(null);
                RouteAdvert advert = entry == null
                        ? RouteAdvert.noRoute(server)
                        : new RouteAdvert(server, entry.path(), entry.cost());
                transport.send(selfId, neighbour, advert);
            }
        }
    }

    private synchronized void onMessage(int fromNodeId, Object message) {
        if (!running) {
            return;
        }
        if (message == OverlaySignal.HELLO) {
            liveness.noteHeard(fromNodeId);
            return;
        }
        if (message == OverlaySignal.GOODBYE) {
            liveness.noteGoodbye(fromNodeId);
            return;
        }
        if (message instanceof RouteAdvert advert) {
            liveness.noteHeard(fromNodeId); // the advert IS the heartbeat
            adverts.store(fromNodeId, advert);
            recomputeAndInstall(); // event-driven speedup; the tick is the guarantee
            return;
        }
        // Everything else is the flow layer's business (the transport
        // adapter passes ANNOUNCE and friends straight through, decoded):
        // FlowAdverts today, the M3 activation messages next.
        BiConsumer<Integer, Object> listener = flowLayerListener;
        if (listener != null) {
            listener.accept(fromNodeId, message);
        }
    }

    /**
     * Purpose: register the flow layer's receiver of NON-routing overlay
     * messages (FlowAdverts, later the activation messages of the M3
     * forwarding milestone) — the flow layer shares the routing channel,
     * as the transport adapter's pass-through already anticipates. The
     * listener runs on the transport's delivery threads; its seams must
     * be synchronized.
     */
    public synchronized void setFlowLayerListener(BiConsumer<Integer, Object> listener) {
        this.flowLayerListener = listener;
    }

    /**
     * Purpose: this node's routing table (for tests, logs and the data
     * plane's FlowEntry mapping).
     */
    public FlowTable table() {
        return table;
    }

    /**
     * Purpose: the failure-detection seam of this node.
     */
    public LivenessService liveness() {
        return liveness;
    }

    /**
     * Purpose: the weight seam of this node (RTT samples go here).
     */
    public LatencyCostService costs() {
        return costs;
    }

    /**
     * Purpose: the reverse-path children of this node for one server —
     * the neighbours whose latest advert routes THROUGH this node (their
     * path's second node is us). This is the FlowEntry Destinations set:
     * where stream data for that server must be replicated.
     */
    public synchronized Set<Integer> destinationsFor(int serverId) {
        Set<Integer> children = new HashSet<>();
        for (int neighbour : liveness.aliveNeighbours()) {
            adverts.advert(neighbour, serverId)
                    .filter(advert -> advert.path().size() > 1 && advert.path().get(1) == selfId)
                    .ifPresent(advert -> children.add(neighbour));
        }
        return children;
    }
}
