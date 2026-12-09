package dev.pl36;

import dev.pl36.routing.FlowTable;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.api.NeighbourListener;
import dev.pl36.routing.api.OverlayTransport;
import dev.pl36.routing.api.Scheduler;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * One node's per-flow forwarding engine — the M3 data plane's state
 * machine: which flows this node must REPLICATE to which downstream
 * neighbours, and how activations travel upstream.
 *
 * <p>Purpose: keep the assignment's per-flow entry
 * {@code { Flow, Cost, Origin, Destinations, State }} as LIVE state: the
 * Destinations are the neighbours that asked for the flow through this
 * node (children on the per-server tree), while Cost and Origin are
 * DERIVED from the routing table at every change — the origin is always
 * the CURRENT parent towards the owning server, never a stored snapshot,
 * so a rerouted tree moves the origin with it (failover needs no extra
 * bookkeeping). A client activates a flow with
 * {@link #want(String)}; the request travels one hop at a time upstream
 * (each node forwards it to its current parent — the assignment's
 * "activation forwarded following the Origin field"), and the client
 * re-sends it every refresh period: idempotent upstream, and the
 * self-healing that re-establishes interest after any reroute.</p>
 *
 * <p>Invariants: all state mutates under this object's monitor (the
 * messenger's threads deliver activations, the scheduler thread refreshes
 * and sweeps); a flow is replicated only towards recorded Destinations
 * and never back towards the arrival neighbour; entries exist only while
 * some downstream neighbour refreshes them (the interest sweep removes
 * unrefreshed ones — garbage collection for state orphaned by reroutes).</p>
 *
 * <p>Failure modes: a lost WantFlow/LeaveFlow only delays activation or
 * deactivation by one refresh period; a dead downstream neighbour is
 * pruned instantly by the liveness listener (and the leave cascades
 * upstream so the server stops promptly); a dead UPSTREAM neighbour needs
 * nothing here — the routing layer reroutes, the client's next refresh
 * walks the new path, and data follows.</p>
 */
public final class FlowForwarder {

    /** One flow's live link state; Cost and Origin derive from the routing table. */
    private record FlowLink(int ownerServer, Set<Integer> destinations, long lastRefreshMillis) {
    }

    private final int selfId;
    private final FlowRegistry registry;
    private final FlowTable table;
    private final LivenessService liveness;
    private final OverlayTransport transport;
    private final Scheduler scheduler;
    private final long refreshPeriodMillis;
    private final long interestTimeoutMillis;
    private final Map<String, FlowLink> links = new HashMap<>();
    private final Set<String> wantedFlows = new HashSet<>();
    private final Set<String> loggedUnknownFlows = new HashSet<>();
    private Scheduler.TaskHandle tickHandle;

    /**
     * @param selfId                the node this process represents
     * @param registry              the flow→server view (who owns the flow)
     * @param table                 the routing table (the live parent/cost
     *                              towards an owner)
     * @param liveness              the failure-detection seam (dead
     *                              downstream neighbours are pruned)
     * @param transport             the overlay control seam (activations
     *                              and leaves travel here)
     * @param scheduler             the time seam (refresh + sweep tick)
     * @param refreshPeriodMillis   how often a client re-sends its
     *                              activations — deliberately the routing
     *                              period, one overlay heartbeat
     * @param interestTimeoutMillis how long an unrefreshed entry may live
     *                              before the sweep removes it
     */
    public FlowForwarder(int selfId, FlowRegistry registry, FlowTable table, LivenessService liveness,
                        OverlayTransport transport, Scheduler scheduler,
                        long refreshPeriodMillis, long interestTimeoutMillis) {
        this.selfId = selfId;
        this.registry = registry;
        this.table = table;
        this.liveness = liveness;
        this.transport = transport;
        this.scheduler = scheduler;
        this.refreshPeriodMillis = refreshPeriodMillis;
        this.interestTimeoutMillis = interestTimeoutMillis;
    }

    /**
     * Purpose: begin participating — prune on neighbour deaths, refresh
     * wanted flows and sweep stale interest every period.
     */
    public synchronized void start() {
        liveness.addListener(new NeighbourListener() {
            @Override
            public void onNeighbourUp(int neighbourId) {
                // nothing: the neighbour's clients will refresh through here
            }

            @Override
            public void onNeighbourDown(int neighbourId, Reason reason) {
                pruneNeighbour(neighbourId);
            }
        });
        tickHandle = scheduler.scheduleAtFixedRate(refreshPeriodMillis, this::refreshAndSweep);
    }

    /**
     * Purpose: stop the refresh/sweep tick (the shutdown-hook counterpart
     * of {@link #start()}).
     */
    public synchronized void stop() {
        if (tickHandle != null) {
            tickHandle.cancel();
        }
    }

    /**
     * Purpose: a client's activation — remember the want and send the
     * first WantFlow upstream right away (the periodic refresh keeps it
     * alive and re-establishes it after reroutes).
     */
    public synchronized void want(String flowId) {
        wantedFlows.add(flowId);
        sendWantUpstream(flowId);
    }

    /**
     * Purpose: a client's withdrawal — forget the want and send a
     * LeaveFlow upstream so the path deactivates (cascading where the flow
     * has no other requester).
     */
    public synchronized void withdraw(String flowId) {
        if (!wantedFlows.remove(flowId)) {
            return;
        }
        registry.serverOf(flowId).flatMap(this::parentTowards)
                .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(flowId)));
    }

    /**
     * Purpose: the receiver of RoutingNode's flow-layer pass-through —
     * activations and leaves from neighbours (FlowAdverts go to the
     * FlowRegistry instead; Main routes them).
     */
    public synchronized void onFlowMessage(int fromNeighbour, Object message) {
        if (message instanceof WantFlow want) {
            onWantFlow(fromNeighbour, want.flowId());
        } else if (message instanceof LeaveFlow leave) {
            onLeaveFlow(fromNeighbour, leave.flowId());
        }
    }

    /**
     * Purpose: the flows this node currently wants (client side).
     */
    public synchronized Set<String> wantedFlows() {
        return Set.copyOf(wantedFlows);
    }

    /**
     * Purpose: one flow's live entry in the assignment's form, derived
     * from the link state plus the routing table — the projection the
     * logs print and the report explains. Empty when this node has no
     * state for the flow.
     */
    public synchronized Optional<FlowEntry> entryFor(String flowId) {
        FlowLink link = links.get(flowId);
        if (link == null) {
            return Optional.empty();
        }
        if (link.ownerServer() == selfId) {
            return Optional.of(FlowEntry.local(flowId, sorted(link.destinations())));
        }
        return parentTowards(link.ownerServer()).map(parent -> new FlowEntry(
                flowId, table.route(link.ownerServer()).orElseThrow().cost(),
                FlowEntry.Origin.REMOTE, parent, sorted(link.destinations()),
                link.destinations().isEmpty() ? FlowEntry.State.INACTIVE : FlowEntry.State.ACTIVE));
    }

    private synchronized void onWantFlow(int fromNeighbour, String flowId) {
        Optional<Integer> owner = registry.serverOf(flowId);
        if (owner.isEmpty()) {
            logOnce(flowId, "WANT from " + fromNeighbour + " but no server owns '" + flowId
                    + "' yet — the client's next refresh retries");
            return;
        }
        int ownerServer = owner.get();
        if (ownerServer == selfId) {
            addDestination(flowId, ownerServer, fromNeighbour);
            return;
        }
        Optional<Integer> parent = parentTowards(ownerServer);
        if (parent.isEmpty()) {
            logOnce(flowId, "WANT from " + fromNeighbour + " but no route to server " + ownerServer
                    + " yet — the client's next refresh retries");
            return;
        }
        if (parent.get() == fromNeighbour) {
            logOnce(flowId, "WANT arrived from " + fromNeighbour + ", which is the upstream towards server "
                    + ownerServer + " — activations never travel downstream, ignored");
            return;
        }
        addDestination(flowId, ownerServer, fromNeighbour);
        transport.send(selfId, parent.get(), new WantFlow(flowId));
    }

    private synchronized void onLeaveFlow(int fromNeighbour, String flowId) {
        FlowLink link = links.get(flowId);
        if (link == null || !link.destinations().contains(fromNeighbour)) {
            return; // stale or duplicate leave — nothing to do
        }
        Set<Integer> remaining = new HashSet<>(link.destinations());
        remaining.remove(fromNeighbour);
        if (remaining.isEmpty()) {
            links.remove(flowId);
            log(flowId, "leave from " + fromNeighbour + ": no destination left, entry inactive");
            if (link.ownerServer() != selfId) {
                parentTowards(link.ownerServer())
                        .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(flowId)));
            }
        } else {
            links.put(flowId, new FlowLink(link.ownerServer(), remaining, link.lastRefreshMillis()));
            log(flowId, "leave from " + fromNeighbour + ": entry now " + entryFor(flowId).orElseThrow());
        }
    }

    /**
     * Purpose: record or refresh one downstream destination; the entry
     * logs on every membership change (the assignment's forward-logging
     * evidence), and refreshes touch only the freshness timestamp.
     */
    private synchronized void addDestination(String flowId, int ownerServer, int destination) {
        FlowLink link = links.get(flowId);
        if (link == null) {
            links.put(flowId, new FlowLink(ownerServer, new HashSet<>(Set.of(destination)),
                    scheduler.nowMillis()));
            log(flowId, "activation from " + destination + ": entry now "
                    + entryFor(flowId).orElseThrow());
            return;
        }
        Set<Integer> destinations = new HashSet<>(link.destinations());
        boolean changed = destinations.add(destination);
        links.put(flowId, new FlowLink(ownerServer, destinations, scheduler.nowMillis()));
        if (changed) {
            log(flowId, "activation from " + destination + ": entry now "
                    + entryFor(flowId).orElseThrow());
        }
    }

    /**
     * Purpose: the periodic client behaviour — re-send every wanted flow's
     * activation along the CURRENT parent (self-healing after reroutes),
     * then sweep the interest of flows nobody refreshed (garbage
     * collection for state orphaned by reroutes or silent deaths). The
     * sweep is an IMPLICIT WITHDRAW: it cascades a LeaveFlow upstream,
     * because the upstream's entry can stay fresh through OTHER
     * children's refreshes forever — only an explicit leave prunes this
     * one destination.
     */
    private synchronized void refreshAndSweep() {
        for (String flowId : wantedFlows) {
            sendWantUpstream(flowId);
        }
        long now = scheduler.nowMillis();
        links.entrySet().removeIf(entry -> {
            FlowLink link = entry.getValue();
            if (now - link.lastRefreshMillis() <= interestTimeoutMillis) {
                return false;
            }
            log(entry.getKey(), "interest expired after " + interestTimeoutMillis
                    + " ms without a refresh — entry removed");
            if (link.ownerServer() != selfId) {
                parentTowards(link.ownerServer())
                        .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(entry.getKey())));
            }
            return true;
        });
    }

    /**
     * Purpose: a neighbour died — prune it from every flow's
     * Destinations instantly; a flow left with no destination ends here
     * and, on relays, the leave cascades upstream so the server stops
     * feeding a dead branch.
     */
    private synchronized void pruneNeighbour(int neighbourId) {
        for (String flowId : links.keySet().toArray(new String[0])) {
            FlowLink link = links.get(flowId);
            if (link == null || !link.destinations().contains(neighbourId)) {
                continue;
            }
            Set<Integer> remaining = new HashSet<>(link.destinations());
            remaining.remove(neighbourId);
            if (remaining.isEmpty()) {
                links.remove(flowId);
                log(flowId, "destination " + neighbourId + " died: no destination left, entry inactive");
                if (link.ownerServer() != selfId) {
                    parentTowards(link.ownerServer())
                            .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(flowId)));
                }
            } else {
                links.put(flowId, new FlowLink(link.ownerServer(), remaining, link.lastRefreshMillis()));
                log(flowId, "destination " + neighbourId + " died: entry now "
                        + entryFor(flowId).orElseThrow());
            }
        }
    }

    /**
     * Purpose: send one activation hop — the flow's owner and this node's
     * CURRENT parent towards it are resolved live, so a rerouted tree is
     * walked without any stored state.
     */
    private synchronized void sendWantUpstream(String flowId) {
        registry.serverOf(flowId).flatMap(this::parentTowards)
                .ifPresent(parent -> transport.send(selfId, parent, new WantFlow(flowId)));
    }

    /**
     * Purpose: the current parent towards a server — the second node of
     * the stored path (the first is this node), i.e. the live Origin of
     * every derived entry.
     */
    private Optional<Integer> parentTowards(int ownerServer) {
        return table.route(ownerServer)
                .filter(route -> route.path().size() > 1)
                .map(route -> route.path().get(1));
    }

    private static List<Integer> sorted(Set<Integer> ids) {
        return List.copyOf(new TreeSet<>(ids));
    }

    private void log(String flowId, String text) {
        System.err.println("[node " + selfId + "] flow '" + flowId + "': " + text);
    }

    private void logOnce(String flowId, String text) {
        if (loggedUnknownFlows.add(flowId + ":" + text)) {
            log(flowId, text);
        }
    }
}
