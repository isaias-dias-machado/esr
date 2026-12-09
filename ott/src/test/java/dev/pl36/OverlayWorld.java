package dev.pl36;

import dev.pl36.routing.FakeClock;
import dev.pl36.routing.FakeTransport;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.RoutingNode;
import dev.pl36.routing.Topology;
import dev.pl36.routing.api.OverlayTransport;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One deterministic in-JVM overlay world with the full M3 stack per node:
 * RoutingNode + FlowRegistry + FlowForwarder on FakeTransport/FakeClock —
 * exactly what Main's OverlayWiring builds, minus sockets. The harness of
 * the M3 data-plane property suites.
 *
 * <p>Purpose: start every node in id order (the later starter wires each
 * pair), route the flow-layer pass-through the way Main does (FlowAdverts
 * to the registry, everything else to the forwarder), and give the tests
 * crash/graceful-stop of whole processes.</p>
 *
 * <p>Invariants: one node id = one process; a crashed node's registry and
 * forwarder stop ticking with it (in production the whole JVM dies).</p>
 */
final class OverlayWorld {
    final FakeClock clock = new FakeClock();
    final FakeTransport transport = new FakeTransport(clock, 42);

    private final Map<Integer, RoutingNode> nodes = new TreeMap<>();
    private final Map<Integer, FlowRegistry> registries = new TreeMap<>();
    private final Map<Integer, FlowForwarder> forwarders = new TreeMap<>();

    OverlayWorld(Topology topology, Map<Integer, Set<String>> ownFlowsByNode) {
        OverlayTransport transportSeam = this.transport;
        for (int id : topology.nodeIds().stream().sorted().toList()) {
            RoutingNode node = new RoutingNode(id, topology, transportSeam, clock);
            FlowRegistry registry = new FlowRegistry(id, ownFlowsByNode.getOrDefault(id, Set.of()),
                    transportSeam, clock, node.table(), node.liveness(),
                    RoutingNode.DEFAULT_PERIOD_MILLIS);
            FlowForwarder forwarder = new FlowForwarder(id, registry, node.table(), node.liveness(),
                    transportSeam, clock, RoutingNode.DEFAULT_PERIOD_MILLIS,
                    DEFAULT_INTEREST_TIMEOUT_MILLIS);
            node.setFlowLayerListener((fromNodeId, message) -> {
                if (message instanceof FlowAdvert) {
                    registry.onFlowMessage(fromNodeId, message);
                } else {
                    forwarder.onFlowMessage(fromNodeId, message);
                }
            });
            nodes.put(id, node);
            registries.put(id, registry);
            forwarders.put(id, forwarder);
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
    }

    /** The sweep timeout used by every forwarder of this world (6 periods). */
    static final long DEFAULT_INTEREST_TIMEOUT_MILLIS =
            6 * RoutingNode.DEFAULT_PERIOD_MILLIS;

    RoutingNode node(int id) {
        return nodes.get(id);
    }

    FlowRegistry registry(int id) {
        return registries.get(id);
    }

    FlowForwarder forwarder(int id) {
        return forwarders.get(id);
    }

    /** KillNode: silent death of the whole process (routing + flow layers). */
    void crash(int id) {
        forwarders.get(id).stop();
        registries.get(id).stop();
        nodes.get(id).crash();
    }

    /** Graceful leave: GOODBYE first (instant detection), then the same death. */
    void stopGracefully(int id) {
        forwarders.get(id).stop();
        registries.get(id).stop();
        nodes.get(id).stopGracefully();
    }

    /** Inject an RTT burst on one endpoint of a link (a latency fault, G6-style). */
    void injectRtt(int fromId, int toId, long rttMillis) {
        for (int i = 0; i < 10; i++) {
            node(fromId).costs().noteRttSample(toId, rttMillis);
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

    /** All flow-layer components keyed per node (test introspection). */
    Map<Integer, FlowForwarder> allForwarders() {
        return new HashMap<>(forwarders);
    }
}
