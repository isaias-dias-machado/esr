package dev.pl36;

import dev.pl36.net.ControlMessage;
import dev.pl36.net.MessageType;
import dev.pl36.net.TcpControlLink;
import dev.pl36.net.TcpControlMessenger;
import dev.pl36.net.UdpDataChannel;
import dev.pl36.net.UdpDataTransport;
import dev.pl36.net.api.ControlMessengerListener;
import dev.pl36.net.api.DataChannelListener;
import dev.pl36.routing.RealScheduler;
import dev.pl36.routing.RoutingNode;
import dev.pl36.routing.RoutingTable;
import dev.pl36.routing.Topology;
import dev.pl36.scenario.Node;
import dev.pl36.scenario.NodeRole;
import dev.pl36.scenario.Scenario;
import dev.pl36.scenario.ScenarioParser;
import dev.pl36.streaming.ConsoleFrameHandler;
import dev.pl36.streaming.MjpegVideoStream;
import dev.pl36.streaming.StreamSink;
import dev.pl36.streaming.StreamSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The single deployable OTT program. Three modes:
 *
 * <ul>
 *   <li>{@code ott <node_id> <scenario.yaml>} — overlay node whose role is
 *       read from the YAML, not the CLI: parses the scenario, prints the
 *       local routing table, and connects to its neighbours over TCP until
 *       stopped (Ctrl-C sends GOODBYE). A {@code server} node additionally
 *       owns and announces the default flow and streams it as clients
 *       activate it; a {@code client} node automatically wants the default
 *       flow (activation refreshed every routing period); a {@code relay}
 *       only forwards.</li>
 *   <li>{@code ott roles <scenario.yaml>} — print one {@code id role ip_addr}
 *       line per node (sorted by node id) so deployment scripts read the
 *       roles from the YAML instead of embedding a role table.</li>
 *   <li>{@code ott server [--video file]... [--flow id]... [--fps n]
 *       [--control port] [--dest host:port]} — an OTT node that <em>owns</em>
 *       flows (one per {@code --video}, flow id = video file name unless
 *       overridden by {@code --flow}) and answers {@code WANT_FLOW} on the
 *       TCP control port (default 25001), streaming to every requester.
 *       {@code --dest} survives only as a test-only push override that
 *       streams to one fixed address immediately, without a control
 *       channel.</li>
 *   <li>{@code ott client [--listen port] [--server host:port] [--want flow]...
 *       [--flow flow]...} — names <em>content</em>, not a server: sends one
 *       {@code WANT_FLOW} per wanted flow to the server's control channel
 *       (default 127.0.0.1:25001) and logs every frame and gap of every
 *       wanted flow arriving on the UDP listen port.</li>
 * </ul>
 *
 * <p>Streaming defaults (push destination {@code 127.0.0.1:25000}, video
 * {@code resorces/movie.Mjpeg}, flow {@code movie.Mjpeg}, 10 fps, client
 * listen port 25000, control port 25001) are overridable by CLI flags;
 * every timer of the program (routing periods, liveness, latency cost,
 * messenger lifecycle, frame rate) is additionally configurable through
 * {@code OTT_*} environment variables — the full list is part of the CLI
 * help. {@code --video}, {@code --want} and {@code --flow} repeat;
 * {@code --want} is an alias of {@code --flow}.</p>
 */
public class Main {

    /** Default push destination of the test-only {@code --dest} override, as in the ProgEx examples. */
    private static final String DEFAULT_DESTINATION = "127.0.0.1:25000";

    /** Default video file, relative to the ott working directory. */
    private static final String DEFAULT_VIDEO_FILE = "resorces/movie.Mjpeg";

    /** Default flow id: the bare file name of the default video (content-addressed). */
    private static final String DEFAULT_FLOW_ID = "movie.Mjpeg";

    /** Default client listen port. */
    private static final int DEFAULT_LISTEN_PORT = 25000;

    /** Default TCP port of the server's control channel. */
    private static final int DEFAULT_CONTROL_PORT = 25001;

    /** Default control address the client sends WANT_FLOW to. */
    private static final String DEFAULT_SERVER_ADDRESS = "127.0.0.1:" + DEFAULT_CONTROL_PORT;

    /** Synthetic node id of the server process in the localhost placeholder. */
    private static final int SERVER_NODE_ID = 0;

    /** Synthetic node id of a client process in the localhost placeholder. */
    private static final int CLIENT_NODE_ID = 1;

    /** First synthetic node id the server assigns to an accepted control connection. */
    private static final int FIRST_CLIENT_NODE_ID = 1;

    /** Flags that may repeat and therefore collect a list of values. */
    private static final Set<String> MULTI_VALUE_FLAGS = Set.of("video", "want", "flow");

    /**
     * Cost-log threshold, fixed default logging behaviour: a route's cost
     * only counts as changed in the routing-table log when it moved by at
     * least 0.1 s (100 ms = 100_000 µs), so smaller EWMA fluctuations never
     * print a new block. Route selection is unaffected — it always uses the
     * exact µs cost. The logged cost itself is displayed in seconds rounded
     * to the millisecond.
     */
    private static final long COST_LOG_THRESHOLD_MICROS = 100_000;

    private static final String HELP = """
            usage:
              ott <node_id> <scenario.yaml>            overlay node; the role comes from the YAML:
                                                       server owns/announces the default flow and streams it
                                                       on activation, client automatically wants the default
                                                       flow, relay only forwards; prints the routing table,
                                                       connects to the scenario neighbours, runs until Ctrl-C
              ott roles <scenario.yaml>                print one "id role ip_addr" line per node (sorted by id), the
                                                       machine-readable form scripts/localhost-demo.sh consumes
              ott server [--video file]... [--flow id]... [--fps n] [--control port] [--dest host:port]
                                                       serve flows (id = video file name), answer WANT_FLOW on
                                                       the control port (default 25001); --dest is a test-only
                                                       push override that streams to one address immediately
              ott client [--listen port] [--server host:port] [--want flow]... [--flow flow]...
                                                       request flows (default movie.Mjpeg) on the server's control
                                                       channel (default 127.0.0.1:25001), log frames/gaps on the
                                                       listen port (default 25000); --want is an alias of --flow
              server/client --node-id <id> --scenario <file>   (both modes, optional)
                                                       also join the routing overlay as scenario node <id>:
                                                       servers anchor their own trees, clients join as leaves
            defaults: video=resorces/movie.Mjpeg flow=movie.Mjpeg fps=10 listen=25000 control=25001 dest=127.0.0.1:25000
            environment (every timer of the program; CLI flags win where they exist, e.g. --fps):
              OTT_ROUTING_PERIOD_MILLIS=500            routing: one recompute + advert round (also the RTT probe rate)
              OTT_LIVENESS_TIMEOUT_MILLIS=2000         routing: neighbour silence before TIMEOUT
              OTT_LIVENESS_SWEEP_MILLIS=100            routing: how often liveness deadlines are checked
              OTT_LATENCY_EWMA_ALPHA=0.3               routing: weight of each RTT sample in the smoothed latency
              OTT_LATENCY_DEFAULT_COST_MICROS=1000    routing: link cost before the first RTT sample (µs);
                                                           afterwards cost = smoothed one-way latency in µs (min 1)
              OTT_CONNECT_TIMEOUT_MILLIS=2000          net: how long one dial attempt may take
              OTT_REDIAL_DELAY_MILLIS=1000             net: pause between attempts to reach/reconnect a neighbour
              OTT_HANDSHAKE_TIMEOUT_MILLIS=5000        net: how long a peer may take to answer HELLO
              OTT_GOODBYE_FLUSH_MILLIS=500             net: how long close() waits for GOODBYEs to leave
              OTT_TREE_LOG_PERIOD_MILLIS=1000          node modes: how often the routing table is checked; on any
                                                       change it is reprinted (numbered, one line per server)
              OTT_FLOW_INTEREST_TIMEOUT_MILLIS=3000    flow layer: unrefreshed per-flow entry lifetime (sweep)
              OTT_FPS=10                              streaming: default frame rate (--fps wins)
            """;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException(HELP);
        }
        OttConfig config = OttConfig.fromEnvironment();
        System.err.println("[ott] config: " + config);
        switch (args[0]) {
            case "server" -> runServer(parseFlags(args), config);
            case "client" -> runClient(parseFlags(args), config);
            case "roles" -> runRoles(args);
            default -> runNode(args, config);
        }
    }

    /**
     * Purpose: overlay node mode — {@code ott <node_id> <scenario.yaml>}.
     * Parses the scenario, prints the local routing table, then joins the
     * overlay over TCP ({@link TcpControlMessenger}) and runs until stopped.
     * The node's role is taken from the scenario YAML, so no role flag is
     * needed on the CLI: a {@code server} node owns the default flow
     * ({@link #DEFAULT_VIDEO_FILE} served as {@link #DEFAULT_FLOW_ID}),
     * announces it to the overlay and streams it as clients activate it;
     * a {@code client} node wants the default flow automatically (the
     * activation is refreshed every routing period — the self-healing) and
     * logs every frame/gap; a {@code relay} only forwards. Streaming
     * therefore starts by itself once the scenario's nodes are up.
     *
     * <p>Every neighbour up/down is logged by the transport. Ctrl-C
     * (SIGINT) and {@code kill} (SIGTERM) run a shutdown hook that closes the
     * messenger, so neighbours receive a GOODBYE; {@code kill -9} (SIGKILL)
     * runs no code, and neighbours detect the loss by EOF instead.</p>
     */
    private static void runNode(String[] args, OttConfig config) throws InterruptedException {
        if (args.length != 2) {
            throw new IllegalArgumentException(HELP);
        }

        int selfId = parseNodeId(args[0]);
        Scenario scenario;
        try {
            scenario = ScenarioParser.parse(Path.of(args[1]));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        Node self = scenario.nodes().stream()
                .filter(node -> node.id() == selfId)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "node id " + selfId + " is not declared in scenario " + args[1]));

        // The role comes from the YAML: servers own (and announce) the default
        // flow and stream it on activation, clients want it, relays just
        // forward — so streaming starts automatically, with no CLI role.
        long framePeriodMillis = 1000L / config.framesPerSecond();
        Map<String, Path> ownedVideos = self.role() == NodeRole.SERVER
                ? Map.of(DEFAULT_FLOW_ID, Path.of(DEFAULT_VIDEO_FILE))
                : Map.of();

        String logTag = self.role().yamlName() + " " + selfId;
        OverlayWiring overlay = OverlayWiring.start(logTag, selfId, scenario, config, ownedVideos, framePeriodMillis);
        Runtime.getRuntime().addShutdownHook(new Thread(overlay::shutdown, "ott-shutdown"));

        switch (self.role()) {
            case SERVER -> System.out.printf(
                    "%s: role server — owns flow '%s' (%s), announced to the overlay; "
                            + "streams as clients activate it%n",
                    logTag, DEFAULT_FLOW_ID, DEFAULT_VIDEO_FILE);
            case CLIENT -> {
                StreamSink sink = new StreamSink(DEFAULT_FLOW_ID, new ConsoleFrameHandler());
                overlay.flowForwarder().setFrameHandler(DEFAULT_FLOW_ID, sink);
                overlay.flowForwarder().want(DEFAULT_FLOW_ID);
                System.out.printf(
                        "%s: role client — wants flow '%s' over the overlay (activation refreshed "
                                + "every %d ms; frames arrive on the scenario data port)%n",
                        logTag, DEFAULT_FLOW_ID, config.routing().routingPeriodMillis());
            }
            case RELAY -> System.out.printf("%s: role relay — forwarding only%n", logTag);
        }

        // The messenger's threads are virtual (daemon) threads and do not keep
        // the JVM alive, so the main thread waits here until the process is
        // stopped; the shutdown hook does the cleanup.
        new CountDownLatch(1).await();
    }

    /**
     * The optional overlay participation of the server and client modes:
     * {@code --node-id <id> --scenario <file>} (both or neither) — the
     * assignment's "the server/client is also an overlay node". When present,
     * the process runs the full routing overlay next to its streaming role,
     * so servers anchor their own trees and clients join as leaves.
     */
    record OverlaySpec(int nodeId, Scenario scenario) {

        /**
         * Purpose: read the pair from CLI flags; null when the mode runs
         * standalone (no overlay).
         *
         * @throws IllegalArgumentException when only one of the two is given
         */
        static OverlaySpec from(Map<String, List<String>> flags) {
            String nodeIdText = singleValue(flags, "node-id", null);
            String scenarioPath = singleValue(flags, "scenario", null);
            if (nodeIdText == null && scenarioPath == null) {
                return null;
            }
            if (nodeIdText == null || scenarioPath == null) {
                throw new IllegalArgumentException("--node-id and --scenario go together");
            }
            try {
                return new OverlaySpec(parseNodeId(nodeIdText), ScenarioParser.parse(Path.of(scenarioPath)));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * One process's routing-overlay wiring, shared by every mode that joins
     * the overlay (node, server, client): the messenger, the verified
     * RoutingNode with RTT-driven weights, the UDP data channel and the
     * change-driven routing-table logger — the composition of Main that makes
     * tlaplus/spec.tla run for real.
     */
    private record OverlayWiring(String logTag,
                                 RoutingNode node,
                                 FlowRegistry flowRegistry,
                                 FlowForwarder flowForwarder,
                                 TcpControlMessenger messenger,
                                 RealScheduler scheduler,
                                 UdpDataTransport dataChannel) {

        /**
         * Purpose: build, start and log one node's overlay wiring.
         *
         * @param config           every timer of this process (read from the env)
         * @param ownedVideos      the videos this node serves, by flow id
         *                         (server mode; empty for relays and
         *                         clients) — announced to the overlay and
         *                         streamed on activation
         * @param framePeriodMillis the frame period of the owned sources
         */
        static OverlayWiring start(String logTag, int selfId, Scenario scenario, OttConfig config,
                                   Map<String, Path> ownedVideos, long framePeriodMillis) {
            RoutingTable routingTable = RoutingTable.from(scenario, selfId);
            System.out.println(routingTable);

            Topology topology = Topology.from(scenario);
            RealScheduler scheduler = new RealScheduler();
            TcpControlMessenger messenger =
                    new TcpControlMessenger(routingTable, scenario.port(), config.messenger());
            ControlMessengerOverlayTransport overlayTransport =
                    new ControlMessengerOverlayTransport(selfId, messenger);
            RoutingNode node = new RoutingNode(selfId, topology, overlayTransport, scheduler, config.routing());
            overlayTransport.bind(node.liveness(), node.costs());

            // The per-hop data channel: same scenario port as the control
            // plane, neighbours from the scenario, gated on live links.
            UdpDataTransport dataChannel =
                    new UdpDataTransport(routingTable, scenario.port(), messenger::isConnected);

            // The flow layer shares the routing channel: the registry maps
            // flow names to owning servers, the forwarder holds the per-flow
            // entries and the data plane — together they are M3.
            FlowRegistry flowRegistry = new FlowRegistry(selfId, ownedVideos.keySet(), overlayTransport,
                    scheduler, node.table(), node.liveness(), config.routing().routingPeriodMillis());
            FlowForwarder flowForwarder = new FlowForwarder(selfId, flowRegistry, node.table(),
                    node.liveness(), overlayTransport, scheduler,
                    config.routing().routingPeriodMillis(), config.flowInterestTimeoutMillis(),
                    dataChannel, ownedVideos, framePeriodMillis);
            flowForwarder.setLogTag(logTag);
            node.setFlowLayerListener((fromNodeId, message) -> {
                if (message instanceof FlowAdvert) {
                    flowRegistry.onFlowMessage(fromNodeId, message);
                } else {
                    flowForwarder.onFlowMessage(fromNodeId, message);
                }
            });
            dataChannel.setListener(flowForwarder::onDatagram);

            // The demo's most important evidence: the routing table, reprinted
            // on every detected change — a numbered header plus one line per
            // server entry, then the alive neighbours and the flow→server view.
            AtomicLong changeSequence = new AtomicLong();
            AtomicReference<String> lastSnapshot = new AtomicReference<>("");
            scheduler.scheduleAtFixedRate(config.treeLogPeriodMillis(), () ->
                    logTableIfChanged(logTag, node, topology, flowRegistry, changeSequence, lastSnapshot));

            messenger.start();
            node.start();
            flowRegistry.start();
            flowForwarder.start();
            dataChannel.start();
            return new OverlayWiring(logTag, node, flowRegistry, flowForwarder, messenger, scheduler, dataChannel);
        }

        /**
         * Purpose: graceful teardown for shutdown hooks — GOODBYE to the
         * neighbours (SIGINT/SIGTERM; {@code kill -9} runs no code), then the
         * data channel and the scheduler.
         */
        void shutdown() {
            logNode(logTag, "shutting down: leaving flows, then GOODBYE to neighbours");
            // LEAVE_FLOW first, while the messenger is still open —
            // node.stopGracefully() closes it (GOODBYE) right after.
            flowForwarder.stop();
            node.stopGracefully();
            flowRegistry.stop();
            dataChannel.close();
            scheduler.close();
        }
    }

    /**
     * Purpose: one node-mode log line, prefixed with the node's ROLE and id
     * (e.g. {@code [server 0]}), in the same format as the transport's.
     */
    private static void logNode(String logTag, String text) {
        System.err.println("[" + logTag + "] " + text);
    }

    /**
     * Purpose: reprint the node's routing table whenever it changes. Every
     * detected change prints a header line carrying the change's sequence
     * number ({@code table change #N:}), then ONE LINE PER SERVER ENTRY —
     * every known route to each server: path, cost (displayed in seconds,
     * rounded to the millisecond), parent and children — and a final line
     * with the alive neighbours and the flow→server view. The mark
     * {@code (winning)} is GLOBAL, not per server: only the route to the
     * owner of each flow in the current view — the route actually carrying
     * streamed data — is marked.
     *
     * <p>Two things keep the log sparse. (1) The snapshot comparison: an
     * unchanged table is not reprinted. (2) The cost-log threshold
     * ({@link #COST_LOG_THRESHOLD_MICROS}): the snapshot carries the cost
     * QUANTIZED to the threshold, so sub-threshold EWMA jitter (the
     * fluctuation of the smoothed RTT) does not count as a change and does
     * not print a new block — only a cost move of at least 0.1 s does. Path,
     * parent, children, alive and flow changes are never thresholded.
     * Route selection itself always uses the exact µs cost.</p>
     */
    private static void logTableIfChanged(String logTag, RoutingNode node, Topology topology,
                                          FlowRegistry flowRegistry, AtomicLong changeSequence,
                                          AtomicReference<String> lastSnapshot) {
        List<String> lines = new ArrayList<>();
        StringBuilder snapshot = new StringBuilder();
        Map<String, Integer> flowView = flowRegistry.currentView();
        // The global winner: the owner(s) of the flows in the current view —
        // only routes to those servers are marked (winning).
        Set<Integer> winningServers = Set.copyOf(flowView.values());
        for (int server : topology.servers().stream().sorted().toList()) {
            StringBuilder line = new StringBuilder("server ").append(server).append(": ");
            StringBuilder snap = new StringBuilder("server ").append(server).append(": ");
            node.table().route(server).ifPresentOrElse(entry -> {
                long costMicros = entry.cost();
                long quantizedCostMicros =
                        Math.floorDiv(costMicros, COST_LOG_THRESHOLD_MICROS) * COST_LOG_THRESHOLD_MICROS;
                String parent = entry.path().size() > 1 ? String.valueOf(entry.path().get(1)) : "self";
                String children = node.destinationsFor(server).toString();
                String mark = winningServers.contains(server) ? " (winning)" : "";
                line.append("path ").append(entry.path())
                        .append(" cost ").append(costSeconds(costMicros))
                        .append(" parent ").append(parent)
                        .append(" children ").append(children)
                        .append(mark);
                snap.append("path ").append(entry.path())
                        .append(" cost~").append(quantizedCostMicros)
                        .append(" parent ").append(parent)
                        .append(" children ").append(children)
                        .append(mark);
            }, () -> {
                line.append("no route");
                snap.append("no route");
            });
            lines.add(line.toString());
            snapshot.append(snap).append('\n');
        }
        StringBuilder tail = new StringBuilder("alive ").append(node.liveness().aliveNeighbours());
        if (!flowView.isEmpty()) {
            tail.append("; flows ").append(flowView);
        }
        lines.add(tail.toString());
        snapshot.append(tail);

        String current = snapshot.toString();
        String previous = lastSnapshot.getAndSet(current);
        if (!current.equals(previous)) {
            long sequence = changeSequence.incrementAndGet();
            logNode(logTag, "table change #" + sequence + ":");
            for (String line : lines) {
                logNode(logTag, "  " + line);
            }
        }
    }

    /**
     * Purpose: format a cost (integer MICROSECONDS) for the log as seconds
     * rounded to the millisecond. 1 ms = 1000 µs, so every µs value maps
     * cleanly to three decimals — e.g. 5576 µs prints as {@code "0.006 s"}.
     */
    private static String costSeconds(long costMicros) {
        return String.format(Locale.ROOT, "%.3f s", costMicros / 1_000_000.0);
    }

    /**
     * Purpose: {@code ott roles <scenario.yaml>} — print one
     * {@code id role ip_addr} line per node, sorted by node id, so
     * {@code scripts/localhost-demo.sh} reads the roles from the YAML itself
     * (single source of truth) instead of embedding a role table. The output
     * is machine-readable: no header, one space-separated triple per line.
     */
    private static void runRoles(String[] args) {
        if (args.length != 2) {
            throw new IllegalArgumentException(HELP);
        }

        try {
            Scenario scenario = ScenarioParser.parse(Path.of(args[1]));
            scenario.nodes().stream()
                    .sorted(Comparator.comparingInt(Node::id))
                    .forEach(node -> System.out.printf("%d %s %s%n",
                            node.id(), node.role().yamlName(), node.ipAddr()));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Purpose: server mode. Without {@code --dest}, run in request mode: own
     * the {@code --video} flows and answer WANT_FLOW on the control port,
     * streaming each requested flow to every requester. With {@code --dest},
     * run the legacy test-only push override: stream immediately to that one
     * address.
     *
     * @param flags CLI flags: video, flow, fps, control, dest
     */
    private static void runServer(Map<String, List<String>> flags, OttConfig config) throws Exception {
        Map<String, Path> ownedFlows = ownedFlows(flags);
        int fps = parsePositiveInt(
                singleValue(flags, "fps", String.valueOf(config.framesPerSecond())), "fps");
        long framePeriodMillis = 1000L / fps;
        String destination = singleValue(flags, "dest", null);
        OverlaySpec overlaySpec = OverlaySpec.from(flags);

        if (destination != null) {
            runServerPush(ownedFlows, parseAddress(destination), framePeriodMillis);
        } else {
            int controlPort = parsePositiveInt(
                    singleValue(flags, "control", String.valueOf(DEFAULT_CONTROL_PORT)), "control");
            runServerRequest(ownedFlows, controlPort, framePeriodMillis, overlaySpec, config);
        }
    }

    /**
     * Purpose: request mode — listen for WANT_FLOW on the control port and
     * serve every owned flow to every requester through one shared UDP data
     * channel. With {@code overlaySpec} present (server mode joined to a
     * scenario node), the process ALSO runs the routing overlay, anchoring
     * its own tree — the assignment's "the streaming server is an overlay
     * node". Runs until killed.
     */
    private static void runServerRequest(Map<String, Path> ownedFlows, int controlPort,
                                         long framePeriodMillis,
                                         OverlaySpec overlaySpec, OttConfig config) throws Exception {
        if (overlaySpec != null) {
            OverlayWiring overlay =
                    OverlayWiring.start("server " + overlaySpec.nodeId(), overlaySpec.nodeId(),
                            overlaySpec.scenario(), config, ownedFlows, framePeriodMillis);
            Runtime.getRuntime().addShutdownHook(new Thread(overlay::shutdown,
                    "ott-shutdown"));
            System.out.printf("server: joined the overlay as node %d (scenario port %d)%n",
                    overlaySpec.nodeId(), overlaySpec.scenario().port());
        }
        TcpControlLink controlLink = TcpControlLink.listen(SERVER_NODE_ID, controlPort, FIRST_CLIENT_NODE_ID);
        UdpDataChannel dataChannel = new UdpDataChannel(0, Map.of());

        FlowDispatcher dispatcher = new FlowDispatcher(controlLink, dataChannel, ownedFlows,
                framePeriodMillis, (nodeId, dataEndpoint) -> {
                    try {
                        int dataPort = Integer.parseInt(dataEndpoint);
                        InetSocketAddress controlPeer = controlLink.peerAddress(nodeId);
                        dataChannel.addPeer(nodeId,
                                new InetSocketAddress(controlPeer.getAddress(), dataPort));
                    } catch (RuntimeException badEndpoint) {
                        System.out.printf("server: bad data endpoint '%s' from node %d: %s%n",
                                dataEndpoint, nodeId, badEndpoint.getMessage());
                    }
                });

        controlLink.setListener(dispatcher);
        dataChannel.start();
        controlLink.start();

        System.out.printf("server: owns flows %s; control port %d; data port %d; waiting for WANT_FLOW%n",
                dispatcher.ownedFlows(), controlPort, dataChannel.localPort());
        new CountDownLatch(1).await();
    }

    /**
     * Purpose: the test-only push override — stream every owned flow at the
     * configured rate to the single fixed {@code destination}, without a
     * control channel, as the original ProgEx-style demo did.
     */
    private static void runServerPush(Map<String, Path> ownedFlows, InetSocketAddress destination,
                                      long framePeriodMillis) throws Exception {
        UdpDataChannel channel = UdpDataChannel.singlePeer(0, CLIENT_NODE_ID, destination);
        channel.start();
        List<MjpegVideoStream> videos = new ArrayList<>();
        List<StreamSource> sources = new ArrayList<>();
        try {
            for (Map.Entry<String, Path> ownedFlow : ownedFlows.entrySet()) {
                MjpegVideoStream video = new MjpegVideoStream(ownedFlow.getValue());
                videos.add(video);
                StreamSource source = new StreamSource(ownedFlow.getKey(), video, channel,
                        List.of(CLIENT_NODE_ID), framePeriodMillis);
                sources.add(source);
                System.out.printf("server: streaming %s as flow '%s' (%d ms/frame) to %s (push override)%n",
                        ownedFlow.getValue(), ownedFlow.getKey(), framePeriodMillis, destination);
                System.out.println("flow-table: " + FlowEntry.local(ownedFlow.getKey(), List.of(CLIENT_NODE_ID)));
                source.start();
            }
            for (StreamSource source : sources) {
                source.awaitTermination();
                System.out.printf("server: end of video, %d frame(s) sent%n", source.framesSent());
            }
        } finally {
            for (MjpegVideoStream video : videos) {
                video.close();
            }
            channel.close();
        }
    }

    /**
     * Purpose: client mode — name the wanted flows (content, not a server),
     * send one WANT_FLOW per flow to the server's control channel, and log
     * every frame and gap of every wanted flow arriving on the UDP listen
     * port. Runs until killed. If the server has no control channel (push
     * override mode), it just listens.
     *
     * @param flags CLI flags: listen, server, want, flow
     */
    private static void runClient(Map<String, List<String>> flags, OttConfig config) throws Exception {
        int listenPort = parsePositiveInt(
                singleValue(flags, "listen", String.valueOf(DEFAULT_LISTEN_PORT)), "listen");
        String serverAddress = singleValue(flags, "server", DEFAULT_SERVER_ADDRESS);
        List<String> wantedFlows = wantedFlows(flags);
        OverlaySpec overlaySpec = OverlaySpec.from(flags);

        // The assignment's "clients are also overlay nodes" — with --node-id +
        // --scenario the client joins the routing overlay and everything
        // (activation AND frames) rides it: per-flow entries build along the
        // tree, the sources' frames hop relay by relay.
        if (overlaySpec != null) {
            OverlayWiring overlay =
                    OverlayWiring.start("client " + overlaySpec.nodeId(), overlaySpec.nodeId(),
                            overlaySpec.scenario(), config, Map.of(), 0);
            Runtime.getRuntime().addShutdownHook(new Thread(overlay::shutdown,
                    "ott-shutdown"));
            System.out.printf("client: joined the overlay as node %d (scenario port %d)%n",
                    overlaySpec.nodeId(), overlaySpec.scenario().port());
            for (String flowId : wantedFlows) {
                StreamSink sink = new StreamSink(flowId, new ConsoleFrameHandler());
                overlay.flowForwarder().setFrameHandler(flowId, sink);
                overlay.flowForwarder().want(flowId);
            }
            System.out.printf("client: wants flows %s over the overlay (activation refreshed every %d ms; "
                            + "frames arrive on the scenario data port)%n",
                    wantedFlows, config.routing().routingPeriodMillis());
            new CountDownLatch(1).await();
            return; // the standalone direct path below is for clients without an overlay
        }

        UdpDataChannel channel = new UdpDataChannel(listenPort, Map.of());
        List<StreamSink> sinks = new ArrayList<>();
        for (String flowId : wantedFlows) {
            sinks.add(new StreamSink(flowId, new ConsoleFrameHandler()));
        }
        // The demultiplexer: fan every inbound datagram out to all sinks on the
        // channel's single receiver thread; each sink filters by its flow id
        // (that filter is the demux). Console logging is fast enough here; if it
        // ever throttles the receiver, hand off per sink instead.
        channel.setListener((DataChannelListener) (fromNodeId, packet) -> {
            for (StreamSink sink : sinks) {
                sink.onDatagram(fromNodeId, packet);
            }
        });
        channel.start();

        System.out.printf("client: listening on port %d for flows %s%n", listenPort, wantedFlows);

        try {
            TcpControlLink controlLink = TcpControlLink.connect(
                    CLIENT_NODE_ID, SERVER_NODE_ID, parseAddress(serverAddress));
            controlLink.setListener(new ControlMessengerListener() {
                @Override
                public void onMessage(int fromNodeId, ControlMessage message) {
                    if (message.type() == MessageType.ANNOUNCE) {
                        System.out.printf("client: server node %d announces flow '%s'%n",
                                fromNodeId, message.flowId());
                    }
                }

                @Override
                public void onNeighborUp(int nodeId) {
                    System.out.printf("client: control link to node %d up%n", nodeId);
                }

                @Override
                public void onNeighborDown(int nodeId) {
                    System.out.printf("client: control link to node %d down%n", nodeId);
                }
            });
            controlLink.start();
            long messageId = 1L;
            for (String flowId : wantedFlows) {
                controlLink.send(SERVER_NODE_ID, new ControlMessage(
                        MessageType.WANT_FLOW, messageId++, flowId, String.valueOf(listenPort)));
            }
            System.out.printf("client: requested flows %s from %s%n", wantedFlows, serverAddress);
        } catch (IOException noControlChannel) {
            System.out.printf("client: no control channel at %s (%s) — listening only%n",
                    serverAddress, noControlChannel.getMessage());
        }

        new CountDownLatch(1).await();
    }

    /**
     * Purpose: parse {@code --flag value} pairs from {@code args[1..]} into a
     * map of value lists. The multi-value flags ({@code --video},
     * {@code --want}, {@code --flow}) accumulate every occurrence; every
     * other flag keeps the last value, as before. Unknown shapes are
     * rejected.
     */
    static Map<String, List<String>> parseFlags(String[] args) {
        Map<String, List<String>> flags = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String flag = args[i];
            if (!flag.startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException(HELP);
            }
            String name = flag.substring(2);
            String value = args[++i];
            if (MULTI_VALUE_FLAGS.contains(name)) {
                flags.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
            } else {
                flags.put(name, new ArrayList<>(List.of(value)));
            }
        }
        return flags;
    }

    /**
     * Purpose: the repeated values of a multi-value flag, or an empty list.
     */
    static List<String> multiValue(Map<String, List<String>> flags, String name) {
        return flags.getOrDefault(name, List.of());
    }

    /**
     * Purpose: the value of a single-value flag (the last one wins), or
     * {@code defaultValue} when the flag is absent.
     */
    static String singleValue(Map<String, List<String>> flags, String name, String defaultValue) {
        List<String> values = flags.get(name);
        return values == null || values.isEmpty() ? defaultValue : values.get(values.size() - 1);
    }

    /**
     * Purpose: the flows a client wants — every {@code --want} and
     * {@code --flow} value ({@code --want} is an alias of {@code --flow}),
     * defaulting to the bare file name of the default video.
     */
    static List<String> wantedFlows(Map<String, List<String>> flags) {
        List<String> wants = new ArrayList<>(multiValue(flags, "want"));
        wants.addAll(multiValue(flags, "flow"));
        return wants.isEmpty() ? List.of(DEFAULT_FLOW_ID) : List.copyOf(wants);
    }

    /**
     * Purpose: the flows a server owns — one per {@code --video}, keyed by
     * the video's file name unless {@code --flow} overrides the ids (then it
     * must repeat exactly once per {@code --video}, to disambiguate two
     * servers serving the same file name).
     *
     * @throws IllegalArgumentException if {@code --flow} neither is omitted
     *                                  nor matches the {@code --video} count
     */
    static Map<String, Path> ownedFlows(Map<String, List<String>> flags) {
        List<String> videos = multiValue(flags, "video");
        if (videos.isEmpty()) {
            videos = List.of(DEFAULT_VIDEO_FILE);
        }
        List<String> flowOverrides = multiValue(flags, "flow");
        Map<String, Path> ownedFlows = new LinkedHashMap<>();
        if (flowOverrides.isEmpty()) {
            for (String video : videos) {
                ownedFlows.put(Path.of(video).getFileName().toString(), Path.of(video));
            }
        } else if (flowOverrides.size() == videos.size()) {
            for (int i = 0; i < videos.size(); i++) {
                ownedFlows.put(flowOverrides.get(i), Path.of(videos.get(i)));
            }
        } else {
            throw new IllegalArgumentException(
                    "--flow must be omitted or repeat once per --video: " + flowOverrides.size()
                            + " flow id(s) for " + videos.size() + " video(s)");
        }
        return ownedFlows;
    }

    /**
     * Purpose: parse a {@code host:port} CLI value.
     *
     * @throws IllegalArgumentException if the text is malformed or the host
     *                                  does not resolve
     */
    private static InetSocketAddress parseAddress(String hostPort) {
        int colonIndex = hostPort.lastIndexOf(':');
        if (colonIndex < 1 || colonIndex == hostPort.length() - 1) {
            throw new IllegalArgumentException("expected host:port, got: " + hostPort);
        }
        String host = hostPort.substring(0, colonIndex);
        int port = parsePositiveInt(hostPort.substring(colonIndex + 1), "port");
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) {
            throw new IllegalArgumentException("cannot resolve host: " + host);
        }
        return address;
    }

    /**
     * Purpose: parse a positive integer CLI value.
     *
     * @throws IllegalArgumentException if the text is not a positive integer
     */
    private static int parsePositiveInt(String raw, String what) {
        try {
            int value = Integer.parseInt(raw);
            if (value <= 0 || ("port".equals(what) && value > 65535)) {
                throw new NumberFormatException("out of range");
            }
            return value;
        } catch (NumberFormatException cause) {
            throw new IllegalArgumentException(what + " must be a positive integer, got: " + raw, cause);
        }
    }

    /**
     * Purpose: parse a scenario node id from the CLI.
     *
     * @throws IllegalArgumentException if the text is not an integer
     */
    private static int parseNodeId(String rawNodeId) {
        try {
            return Integer.parseInt(rawNodeId);
        } catch (NumberFormatException cause) {
            throw new IllegalArgumentException(
                    "node id must be an integer, got: " + rawNodeId, cause);
        }
    }
}
