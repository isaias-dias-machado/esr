package dev.pl36;

import dev.pl36.net.LoopbackMessenger;
import dev.pl36.net.api.DataChannel;
import dev.pl36.net.api.DataChannelListener;
import dev.pl36.routing.FakeClock;
import dev.pl36.routing.FakeTransport;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.RoutingNode;
import dev.pl36.routing.Topology;
import dev.pl36.routing.api.OverlayTransport;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One deterministic in-JVM overlay world with the full M3 stack per node:
 * RoutingNode + FlowRegistry + FlowForwarder on FakeTransport/FakeClock,
 * plus a per-node LoopbackMessenger data plane with send counting — exactly
 * what Main's OverlayWiring builds, minus sockets. The harness of the M3
 * data-plane property suites.
 *
 * <p>Purpose: start every node in id order (the later starter wires each
 * pair), route the flow-layer pass-through the way Main does (FlowAdverts
 * to the registry, everything else to the forwarder), wire the data plane
 * along the topology's edges, and give the tests crash/graceful-stop of
 * whole processes plus per-link datagram counters.</p>
 *
 * <p>Invariants: one node id = one process; a crashed node's registry,
 * forwarder and data links die with it (in production the whole JVM
 * dies).</p>
 */
final class OverlayWorld {
    final FakeClock clock = new FakeClock();
    final FakeTransport transport = new FakeTransport(clock, 42);

    private final Map<Integer, RoutingNode> nodes = new TreeMap<>();
    private final Map<Integer, FlowRegistry> registries = new TreeMap<>();
    private final Map<Integer, FlowForwarder> forwarders = new TreeMap<>();
    private final Map<Integer, CountingDataChannel> dataChannels = new TreeMap<>();
    private final Map<Integer, LoopbackMessenger> dataMessengers = new TreeMap<>();

    /** The sweep timeout used by every forwarder of this world (6 periods). */
    static final long DEFAULT_INTEREST_TIMEOUT_MILLIS = 6 * RoutingNode.DEFAULT_PERIOD_MILLIS;

    /**
     * @param topology           the static overlay graph
     * @param ownedVideosByNode  per node, the flow id → video file it serves
     *                           (server nodes; empty for relays and clients)
     * @param framePeriodMillis  the frame period of every owned source —
     *                           large (e.g. 100_000) for activation-only
     *                           tests, small (e.g. 50) for streaming tests
     */
    OverlayWorld(Topology topology, Map<Integer, Map<String, Path>> ownedVideosByNode,
                 long framePeriodMillis) {
        OverlayTransport transportSeam = this.transport;
        for (int id : topology.nodeIds().stream().sorted().toList()) {
            Map<String, Path> ownedVideos = ownedVideosByNode.getOrDefault(id, Map.of());
            RoutingNode node = new RoutingNode(id, topology, transportSeam, clock);
            LoopbackMessenger dataMessenger = new LoopbackMessenger(id);
            CountingDataChannel dataChannel = new CountingDataChannel(dataMessenger);
            FlowRegistry registry = new FlowRegistry(id, ownedVideos.keySet(),
                    transportSeam, clock, node.table(), node.liveness(),
                    RoutingNode.DEFAULT_PERIOD_MILLIS);
            FlowForwarder forwarder = new FlowForwarder(id, registry, node.table(), node.liveness(),
                    transportSeam, clock, RoutingNode.DEFAULT_PERIOD_MILLIS,
                    DEFAULT_INTEREST_TIMEOUT_MILLIS, dataChannel, ownedVideos, framePeriodMillis);
            node.setFlowLayerListener((fromNodeId, message) -> {
                if (message instanceof FlowAdvert) {
                    registry.onFlowMessage(fromNodeId, message);
                } else {
                    forwarder.onFlowMessage(fromNodeId, message);
                }
            });
            dataChannel.setListener(forwarder::onDatagram);
            nodes.put(id, node);
            registries.put(id, registry);
            forwarders.put(id, forwarder);
            dataChannels.put(id, dataChannel);
            dataMessengers.put(id, dataMessenger);
        }
        // Wire the data plane along the topology's edges (each pair once).
        for (int id : nodes.keySet()) {
            for (int neighbour : topology.neighboursOf(id)) {
                if (neighbour > id) {
                    dataMessengers.get(id).wire(dataMessengers.get(neighbour));
                }
            }
        }
        for (RoutingNode node : nodes.values()) {
            node.start();
        }
        for (FlowRegistry registry : registries.values()) {
            registry.start();
        }
        for (FlowForwarder forwarder : forwarders.values()) {
            forwarder.start();
        }
        for (CountingDataChannel dataChannel : dataChannels.values()) {
            dataChannel.start();
        }
    }

    RoutingNode node(int id) {
        return nodes.get(id);
    }

    FlowRegistry registry(int id) {
        return registries.get(id);
    }

    FlowForwarder forwarder(int id) {
        return forwarders.get(id);
    }

    /** Datagrams node {@code fromId} sent to {@code toId} on the data plane. */
    long dataSends(int fromId, int toId) {
        return dataChannels.get(fromId).sendsTo(toId);
    }

    /** KillNode: silent death of the whole process (routing + flow layers + links). */
    void crash(int id) {
        forwarders.get(id).stop();
        registries.get(id).stop();
        nodes.get(id).crash();
        dataMessengers.get(id).close();
    }

    /** Graceful leave: GOODBYE first (instant detection), then the same death. */
    void stopGracefully(int id) {
        forwarders.get(id).stop();
        registries.get(id).stop();
        nodes.get(id).stopGracefully();
        dataMessengers.get(id).close();
    }

    /** Inject an RTT burst (µs) on one endpoint of a link (a latency fault, G6-style). */
    void injectRtt(int fromId, int toId, long rttMicros) {
        for (int i = 0; i < 10; i++) {
            node(fromId).costs().noteRttSample(toId, rttMicros);
        }
    }

    /** Convenience: the liveness timeout of every node of this world. */
    static long livenessTimeout() {
        return LivenessService.DEFAULT_TIMEOUT_MILLIS;
    }

    /** Convenience: the routing/refresh period of every node of this world. */
    static long period() {
        return RoutingNode.DEFAULT_PERIOD_MILLIS;
    }

    /**
     * The per-hop data channel of tests: a LoopbackMessenger that counts
     * every send per destination, so one-copy-per-link assertions are
     * exact.
     */
    static final class CountingDataChannel implements DataChannel {
        private final LoopbackMessenger messenger;
        private final Map<Integer, Long> sendsByDestination = new HashMap<>();

        CountingDataChannel(LoopbackMessenger messenger) {
            this.messenger = messenger;
        }

        @Override
        public void sendDatagram(int destinationNodeId, byte[] packet) {
            sendsByDestination.merge(destinationNodeId, 1L, Long::sum);
            messenger.sendDatagram(destinationNodeId, packet);
        }

        @Override
        public void setListener(DataChannelListener listener) {
            messenger.setListener(listener);
        }

        @Override
        public void start() {
            messenger.start();
        }

        @Override
        public void close() {
            messenger.close();
        }

        long sendsTo(int destinationNodeId) {
            return sendsByDestination.getOrDefault(destinationNodeId, 0L);
        }
    }
}
