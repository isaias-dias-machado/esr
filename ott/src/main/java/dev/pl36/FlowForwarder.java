package dev.pl36;

import dev.pl36.net.DataPacketHeader;
import dev.pl36.net.api.DataChannel;
import dev.pl36.net.api.DataChannelListener;
import dev.pl36.routing.FlowTable;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.api.NeighbourListener;
import dev.pl36.routing.api.OverlayTransport;
import dev.pl36.routing.api.Scheduler;
import dev.pl36.streaming.MjpegVideoStream;
import dev.pl36.streaming.StreamSource;

import java.io.IOException;
import java.nio.file.Path;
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
 * self-healing that re-establishes interest after any reroute. On the
 * data plane, {@link #onDatagram} forwards every frame to the entry's
 * Destinations minus the arrival neighbour (one copy per link), the
 * owning server drives one {@link dev.pl36.streaming.StreamSource} per
 * flow with destinations read live, and a client's registered sink
 * consumes the frames it asked for.</p>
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
    /** Log prefix, e.g. {@code "server 0"} — set by Main from the YAML role. */
    private String logTag;
    private final FlowRegistry registry;
    private final FlowTable table;
    private final LivenessService liveness;
    private final OverlayTransport transport;
    private final Scheduler scheduler;
    private final long refreshPeriodMillis;
    private final long interestTimeoutMillis;
    private final DataChannel dataChannel;
    private final Map<String, Path> ownedVideos;
    private final long framePeriodMillis;
    private final Map<String, FlowLink> links = new HashMap<>();
    private final Set<String> wantedFlows = new HashSet<>();
    private final Set<String> loggedUnknownFlows = new HashSet<>();
    private final Map<String, DataChannelListener> frameHandlers = new HashMap<>();
    private final Map<String, StreamSource> sources = new HashMap<>();
    private final Map<String, Scheduler.TaskHandle> frameTicks = new HashMap<>();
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
     * @param scheduler             the time seam (refresh + sweep + frame
     *                              ticks)
     * @param refreshPeriodMillis   how often a client re-sends its
     *                              activations — deliberately the routing
     *                              period, one overlay heartbeat
     * @param interestTimeoutMillis how long an unrefreshed entry may live
     *                              before the sweep removes it
     * @param dataChannel           the per-hop data channel (frame
     *                              forwarding and the owned sources send
     *                              here)
     * @param ownedVideos           the videos this node serves, by flow id
     *                              (server mode; empty on relays and
     *                              clients)
     * @param framePeriodMillis     the frame period of the owned sources
     *                              (the inverse of --fps)
     */
    public FlowForwarder(int selfId, FlowRegistry registry, FlowTable table, LivenessService liveness,
                        OverlayTransport transport, Scheduler scheduler,
                        long refreshPeriodMillis, long interestTimeoutMillis,
                        DataChannel dataChannel, Map<String, Path> ownedVideos, long framePeriodMillis) {
        this.selfId = selfId;
        this.registry = registry;
        this.table = table;
        this.liveness = liveness;
        this.transport = transport;
        this.scheduler = scheduler;
        this.refreshPeriodMillis = refreshPeriodMillis;
        this.interestTimeoutMillis = interestTimeoutMillis;
        this.dataChannel = dataChannel;
        this.ownedVideos = Map.copyOf(ownedVideos);
        this.framePeriodMillis = framePeriodMillis;
        this.logTag = "node " + selfId;
    }

    /**
     * Purpose: set the log prefix (role + id, e.g. {@code "client 2"}) —
     * called by the composition root once the node's role is known.
     */
    public void setLogTag(String logTag) {
        this.logTag = logTag;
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
     * Purpose: graceful shutdown — withdraw every wanted flow first (a
     * LeaveFlow upstream while the messenger is still open, so the path
     * deactivates immediately instead of lingering until the interest
     * sweep), then stop the refresh/sweep tick and every owned source.
     */
    public synchronized void stop() {
        for (String flowId : wantedFlows.toArray(new String[0])) {
            withdraw(flowId);
        }
        if (tickHandle != null) {
            tickHandle.cancel();
        }
        for (String flowId : sources.keySet().toArray(new String[0])) {
            stopSource(flowId, "node shutting down");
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
     * Purpose: register this CLIENT's sink for a flow — every datagram of
     * that flow that reaches this node (whether it also forwards
     * downstream or not) is handed to the handler.
     */
    public synchronized void setFrameHandler(String flowId, DataChannelListener handler) {
        frameHandlers.put(flowId, handler);
    }

    /**
     * Purpose: the data-plane entry point — one datagram arrived from a
     * neighbour. Parse only the header (flow id + sequence), forward the
     * RAW datagram to every destination except the arrival neighbour (one
     * copy per link, never back upstream), and deliver to this node's own
     * sink when it wants the flow. The forward of each frame is logged —
     * the assignment's "each forward logs debug information".
     *
     * <p>Failure modes: a malformed datagram is dropped (logged once per
     * node); a datagram for a flow with no entry and no local want is
     * dropped and logged once — normal during the repair window after a
     * reroute, while data still trickles along the old path.</p>
     */
    public synchronized void onDatagram(int fromNodeId, byte[] packet) {
        DataPacketHeader header;
        try {
            header = DataPacketHeader.decode(packet);
        } catch (RuntimeException malformed) {
            logOnce("malformed", "dropping malformed datagram from " + fromNodeId
                    + ": " + malformed.getMessage());
            return;
        }
        DataChannelListener localSink = frameHandlers.get(header.flowId());
        FlowLink link = links.get(header.flowId());
        if (link == null) {
            if (localSink != null && wantedFlows.contains(header.flowId())) {
                localSink.onDatagram(fromNodeId, packet);
            } else {
                logOnce(header.flowId(), "datagram seq " + header.sequenceNumber() + " from "
                        + fromNodeId + " but no entry and no local want — dropped");
            }
            return;
        }
        List<Integer> forwardedTo = new java.util.ArrayList<>();
        for (int destination : link.destinations()) {
            if (destination == fromNodeId) {
                continue; // never back towards the arrival neighbour
            }
            try {
                dataChannel.sendDatagram(destination, packet);
                forwardedTo.add(destination);
            } catch (RuntimeException linkDown) {
                log(header.flowId(), "cannot forward seq " + header.sequenceNumber() + " to "
                        + destination + ": " + linkDown.getMessage());
            }
        }
        System.err.println("[" + logTag + "] forward flow=" + header.flowId()
                + " seq=" + header.sequenceNumber() + " from " + fromNodeId
                + (forwardedTo.isEmpty() ? " (no destination)" : " to " + forwardedTo));
        if (localSink != null && wantedFlows.contains(header.flowId())) {
            localSink.onDatagram(fromNodeId, packet);
        }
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
                flowId, table.route(link.ownerServer()).map(route -> route.cost()).orElse(0L),
                FlowEntry.Origin.REMOTE, parent, sorted(link.destinations()),
                link.destinations().isEmpty() ? FlowEntry.State.INACTIVE : FlowEntry.State.ACTIVE));
    }

    /**
     * Purpose: the entry as a log string, tolerant of a vanished route to
     * the owner (reroute / server-death window before the sweep): never
     * throws on the messenger's delivery thread.
     */
    private String entryText(String flowId) {
        return entryFor(flowId).map(FlowEntry::toString)
                .orElse("no entry (no route to the owner right now)");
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
            if (link.ownerServer() == selfId) {
                stopSource(flowId, "no destination left");
            } else {
                parentTowards(link.ownerServer())
                        .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(flowId)));
            }
        } else {
            links.put(flowId, new FlowLink(link.ownerServer(), remaining, link.lastRefreshMillis()));
            log(flowId, "leave from " + fromNeighbour + ": entry now " + entryText(flowId));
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
                    + entryText(flowId));
            if (ownerServer == selfId) {
                ensureSourceRunning(flowId);
            }
            return;
        }
        Set<Integer> destinations = new HashSet<>(link.destinations());
        boolean changed = destinations.add(destination);
        links.put(flowId, new FlowLink(ownerServer, destinations, scheduler.nowMillis()));
        if (changed) {
            log(flowId, "activation from " + destination + ": entry now "
                    + entryText(flowId));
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
            if (link.ownerServer() == selfId) {
                stopSource(entry.getKey(), "interest expired");
            } else {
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
                if (link.ownerServer() == selfId) {
                    // NOT stopped: a death mid-stream means a repair may
                    // re-route interest to a new destination — the source
                    // idles (paused, see pumpOneFrame) and resumes the SAME
                    // sequence when the refresh walks the repaired tree.
                    // Explicit leaves and the sweep stop sources instead.
                    log(flowId, "source idling until a repaired path re-activates it");
                } else {
                    parentTowards(link.ownerServer())
                            .ifPresent(parent -> transport.send(selfId, parent, new LeaveFlow(flowId)));
                }
            } else {
                links.put(flowId, new FlowLink(link.ownerServer(), remaining, link.lastRefreshMillis()));
                log(flowId, "destination " + neighbourId + " died: entry now "
                        + entryText(flowId));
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

    /**
     * Purpose: start this SERVER's source for one owned flow on its first
     * activation — the destinations are read LIVE from the entry on every
     * frame, so later activations simply join the running stream. Frames
     * are pumped by the process scheduler (deterministic on the fakes,
     * RealScheduler in production).
     */
    private synchronized void ensureSourceRunning(String flowId) {
        if (sources.containsKey(flowId) || !ownedVideos.containsKey(flowId)) {
            return;
        }
        Path videoPath = ownedVideos.get(flowId);
        try {
            MjpegVideoStream video = new MjpegVideoStream(videoPath);
            StreamSource source = new StreamSource(flowId, video, dataChannel,
                    () -> currentDestinations(flowId), framePeriodMillis);
            sources.put(flowId, source);
            frameTicks.put(flowId, scheduler.scheduleAtFixedRate(framePeriodMillis,
                    () -> pumpOneFrame(flowId)));
            log(flowId, "source started from " + videoPath
                    + " (frame period " + framePeriodMillis + " ms)");
        } catch (IOException | RuntimeException failure) {
            log(flowId, "cannot serve '" + videoPath + "': " + failure);
        }
    }

    /**
     * Purpose: the frame tick of one owned flow — send one frame, PAUSING
     * while no destination exists (the source neither consumes video nor
     * advances the sequence during a repair window, so the repaired path
     * resumes the stream exactly where it stopped), and stop at the end
     * of the video or on a read failure (a dead video must not spin the
     * scheduler).
     */
    private synchronized void pumpOneFrame(String flowId) {
        StreamSource source = sources.get(flowId);
        if (source == null) {
            return;
        }
        if (currentDestinations(flowId).isEmpty()) {
            return; // idle: no destination, no frame consumed
        }
        try {
            if (!source.sendNextFrame()) {
                stopSource(flowId, "end of video after " + source.framesSent() + " frame(s)");
            }
        } catch (IOException videoFailure) {
            stopSource(flowId, "video read failed: " + videoFailure.getMessage());
        }
    }

    /**
     * Purpose: stop one owned flow's source and its frame tick.
     */
    private synchronized void stopSource(String flowId, String reason) {
        StreamSource source = sources.remove(flowId);
        Scheduler.TaskHandle frameTick = frameTicks.remove(flowId);
        if (frameTick != null) {
            frameTick.cancel();
        }
        if (source != null) {
            source.stop();
            log(flowId, "source stopped: " + reason);
        }
    }

    /**
     * Purpose: the live destination view of one flow, for the owned
     * sources' per-frame reads (empty when no entry exists).
     */
    private synchronized List<Integer> currentDestinations(String flowId) {
        FlowLink link = links.get(flowId);
        return link == null ? List.of() : sorted(link.destinations());
    }

    private static List<Integer> sorted(Set<Integer> ids) {
        return List.copyOf(new TreeSet<>(ids));
    }

    private void log(String flowId, String text) {
        System.err.println("[" + logTag + "] flow '" + flowId + "': " + text);
    }

    private void logOnce(String flowId, String text) {
        if (loggedUnknownFlows.add(flowId + ":" + text)) {
            log(flowId, text);
        }
    }
}
