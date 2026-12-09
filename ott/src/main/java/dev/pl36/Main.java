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
 *   <li>{@code ott <node_id> <scenario.yaml>} — overlay node: parses the
 *       scenario, prints the local routing table, and connects to its
 *       neighbours over TCP until stopped (Ctrl-C sends GOODBYE).</li>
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
 * every timer of the program (routing periods, liveness, latency buckets,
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

    private static final String HELP = """
            usage:
              ott <node_id> <scenario.yaml>            overlay node: print routing table, connect to the
                                                       scenario neighbours over TCP, run until Ctrl-C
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
              OTT_LATENCY_LOW_THRESHOLD_MILLIS=25      routing: one-way latency at/below -> link cost 1
              OTT_LATENCY_HIGH_THRESHOLD_MILLIS=100    routing: one-way latency at/above -> link cost 3
              OTT_CONNECT_TIMEOUT_MILLIS=2000          net: how long one dial attempt may take
              OTT_REDIAL_DELAY_MILLIS=1000             net: pause between attempts to reach/reconnect a neighbour
              OTT_HANDSHAKE_TIMEOUT_MILLIS=5000        net: how long a peer may take to answer HELLO
              OTT_GOODBYE_FLUSH_MILLIS=500             net: how long close() waits for GOODBYEs to leave
              OTT_TREE_LOG_PERIOD_MILLIS=1000          node modes: how often the routing-tree snapshot is logged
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
     * Parses the scenario, prints the local routing table (each printed
     * node carries its role), then joins the
     * overlay over TCP ({@link TcpControlMessenger}) and runs until stopped.
     *
     * <p>Every neighbour up/down is logged by the transport; the listener
     * here adds the list of neighbours connected after each change. Ctrl-C
     * (SIGINT) and {@code kill} (SIGTERM) run a shutdown hook that closes the
     * messenger, so neighbours receive a GOODBYE; {@code kill -9} (SIGKILL)
     * runs no code, and neighbours detect the loss by EOF instead.</p>
     *
     * <p>The node also opens its UDP data channel ({@link UdpDataTransport})
     * on the same port. Not wired yet: routing and streaming — the control
     * listener only logs messages and the data listener only counts
     * datagrams per neighbour (totals printed on exit).</p>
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

        OverlayWiring overlay = OverlayWiring.start(selfId, scenario, config, Set.of());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> overlay.shutdown(selfId), "ott-shutdown"));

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
     * change-driven tree logger — the composition of Main that makes
     * tlaplus/spec.tla run for real.
     */
    private record OverlayWiring(RoutingNode node,
                                 FlowRegistry flowRegistry,
                                 FlowForwarder flowForwarder,
                                 TcpControlMessenger messenger,
                                 RealScheduler scheduler,
                                 UdpDataTransport dataChannel,
                                 ConcurrentHashMap<Integer, AtomicLong> datagramsByNeighbour) {

        /**
         * Purpose: build, start and log one node's overlay wiring.
         *
         * @param config    every timer of this process (read from the env)
         * @param ownedFlows the flow ids this node serves (server mode;
         *                   empty for relays and clients) — announced to the
         *                   overlay so any node can map a flow to its server
         */
        static OverlayWiring start(int selfId, Scenario scenario, OttConfig config, Set<String> ownedFlows) {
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

            // The flow layer shares the routing channel: the registry maps
            // flow names to owning servers (its own flows + the ANNOUNCE
            // adverts it learns), and re-announces its full view every
            // period — M3's first half.
            FlowRegistry flowRegistry = new FlowRegistry(selfId, ownedFlows, overlayTransport, scheduler,
                    node.table(), node.liveness(), config.routing().routingPeriodMillis());
            // The M3 data plane's state machine: activations travel upstream
            // through it (WANT_FLOW/LEAVE_FLOW), per-flow entries live here.
            FlowForwarder flowForwarder = new FlowForwarder(selfId, flowRegistry, node.table(),
                    node.liveness(), overlayTransport, scheduler,
                    config.routing().routingPeriodMillis(), config.flowInterestTimeoutMillis());
            node.setFlowLayerListener((fromNodeId, message) -> {
                if (message instanceof FlowAdvert) {
                    flowRegistry.onFlowMessage(fromNodeId, message);
                } else {
                    flowForwarder.onFlowMessage(fromNodeId, message);
                }
            });

            // The demo's most important evidence: the per-server trees (parent
            // and children) plus the flow→server view, logged when they change
            // rather than every period.
            AtomicReference<String> lastTree = new AtomicReference<>("");
            scheduler.scheduleAtFixedRate(config.treeLogPeriodMillis(), () ->
                    logTreeIfChanged(selfId, node, topology, flowRegistry, lastTree));

            // The data channel shares the scenario port (UDP) and asks the
            // control channel whether a neighbour's link is up before sending.
            UdpDataTransport dataChannel =
                    new UdpDataTransport(routingTable, scenario.port(), messenger::isConnected);
            // Data-plane forwarding (M3) is not wired yet: count datagrams per
            // neighbour, log the first one from each.
            ConcurrentHashMap<Integer, AtomicLong> datagramsByNeighbour = new ConcurrentHashMap<>();
            dataChannel.setListener((fromNodeId, packet) -> {
                long count = datagramsByNeighbour
                        .computeIfAbsent(fromNodeId, id -> new AtomicLong())
                        .incrementAndGet();
                if (count == 1) {
                    logNode(selfId, "first datagram from " + fromNodeId + " (" + packet.length
                            + " bytes); no forwarding wired yet, counting only");
                }
            });

            messenger.start();
            node.start();
            flowRegistry.start();
            flowForwarder.start();
            dataChannel.start();
            return new OverlayWiring(node, flowRegistry, flowForwarder, messenger, scheduler,
                    dataChannel, datagramsByNeighbour);
        }

        /**
         * Purpose: graceful teardown for shutdown hooks — GOODBYE to the
         * neighbours (SIGINT/SIGTERM; {@code kill -9} runs no code), then the
         * data channel and the scheduler.
         */
        void shutdown(int selfId) {
            logNode(selfId, "shutting down: sending GOODBYE to neighbours");
            node.stopGracefully(); // cancels the ticks; unregister closes the messenger (GOODBYE)
            flowRegistry.stop();
            flowForwarder.stop();
            dataChannel.close();
            scheduler.close();
            logNode(selfId, "shutting down: datagrams received per neighbour " + datagramsByNeighbour);
        }
    }

    /**
     * Purpose: one node-mode log line, in the same format as the transport's.
     */
    private static void logNode(int selfId, String text) {
        System.err.println("[node " + selfId + "] " + text);
    }

    /**
     * Purpose: print the per-server routing trees (path, cost, parent and
     * children — the professor's most-wanted evidence) plus the flow→server
     * view, when they change, so the log stays sparse while every reroute
     * and every learned flow is visible.
     */
    private static void logTreeIfChanged(int selfId, RoutingNode node, Topology topology,
                                        FlowRegistry flowRegistry, AtomicReference<String> lastTree) {
        StringBuilder snapshot = new StringBuilder();
        for (int server : topology.servers().stream().sorted().toList()) {
            snapshot.append("server ").append(server).append(": ");
            node.table().route(server).ifPresentOrElse(entry -> {
                snapshot.append("path ").append(entry.path())
                        .append(" cost ").append(entry.cost())
                        .append(" parent ")
                        .append(entry.path().size() > 1 ? entry.path().get(1) : "self")
                        .append(" children ").append(node.destinationsFor(server));
            }, () -> snapshot.append("no route"));
            snapshot.append("; ");
        }
        snapshot.append("alive ").append(node.liveness().aliveNeighbours());
        Map<String, Integer> flowView = flowRegistry.currentView();
        if (!flowView.isEmpty()) {
            snapshot.append("; flows ").append(flowView);
        }
        String current = snapshot.toString();
        String previous = lastTree.getAndSet(current);
        if (!current.equals(previous)) {
            logNode(selfId, "tree: " + current);
        }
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
                    OverlayWiring.start(overlaySpec.nodeId(), overlaySpec.scenario(), config,
                            ownedFlows.keySet());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> overlay.shutdown(overlaySpec.nodeId()),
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

        // The assignment's "clients are also overlay nodes": with --node-id +
        // --scenario the client joins the routing overlay next to its
        // streaming role, so routes to the streamers are maintained for it
        // too (the data path stays direct until the M3 forwarding milestone).
        if (overlaySpec != null) {
            OverlayWiring overlay =
                    OverlayWiring.start(overlaySpec.nodeId(), overlaySpec.scenario(), config, Set.of());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> overlay.shutdown(overlaySpec.nodeId()),
                    "ott-shutdown"));
            System.out.printf("client: joined the overlay as node %d (scenario port %d)%n",
                    overlaySpec.nodeId(), overlaySpec.scenario().port());
            // The overlay data plane's activation: the per-flow entries build
            // along the routing tree (until P4 wires the frames, the direct
            // path below keeps streaming).
            for (String flowId : wantedFlows) {
                overlay.flowForwarder().want(flowId);
            }
            System.out.printf("client: activated flows %s over the overlay (refreshed every %d ms)%n",
                    wantedFlows, config.routing().routingPeriodMillis());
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
