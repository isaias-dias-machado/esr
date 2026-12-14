package dev.pl36;

import dev.pl36.routing.FakeClock;
import dev.pl36.routing.FakeTransport;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.RoutingNode;
import dev.pl36.routing.Topology;
import dev.pl36.routing.TopologyFixtures;
import dev.pl36.scenario.Neighbor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The FlowRegistry over the routing fixtures — the M3 data plane's first
 * property suite: a flow NAME must become an owner SERVER on every node
 * (learned from periodic ANNOUNCE state transfer), and a retired or dead
 * server's flows must VANISH everywhere, using nothing but the routing
 * layer's verified machinery (wholesale advert replacement, liveness
 * events, and the routability filter).
 *
 * <p>Style follows the routing suite: FakeClock + FakeTransport, exact
 * convergence bounds, no sleeps. The FlowWorld harness wires one
 * RoutingNode plus one FlowRegistry per fixture node, exactly the way
 * Main's OverlayWiring does it.</p>
 */
class FlowRegistryTest {

    private static final long PERIOD = RoutingNode.DEFAULT_PERIOD_MILLIS;
    private static final long TIMEOUT = LivenessService.DEFAULT_TIMEOUT_MILLIS;

    /**
     * One deterministic in-JVM overlay world with a FlowRegistry per node:
     * the routing nodes provide the liveness and route state the registry
     * filters on; the registries ride the same transport.
     */
    private static final class FlowWorld {
        final FakeClock clock = new FakeClock();
        final FakeTransport transport = new FakeTransport(clock, 42);
        private final Map<Integer, RoutingNode> nodes = new TreeMap<>();
        private final Map<Integer, FlowRegistry> registries = new TreeMap<>();

        FlowWorld(Topology topology, Map<Integer, Set<String>> ownFlowsByNode) {
            for (int id : topology.nodeIds().stream().sorted().toList()) {
                RoutingNode node = new RoutingNode(id, topology, transport, clock);
                FlowRegistry registry = new FlowRegistry(id, ownFlowsByNode.getOrDefault(id, Set.of()),
                        transport, clock, node.table(), node.liveness(), PERIOD);
                node.setFlowLayerListener(registry::onFlowMessage);
                nodes.put(id, node);
                registries.put(id, registry);
            }
            for (RoutingNode node : nodes.values()) {
                node.start();
            }
            for (FlowRegistry registry : registries.values()) {
                registry.start();
            }
        }

        FlowRegistry registry(int id) {
            return registries.get(id);
        }

        /** KillNode: silent death of the whole process (routing + registry). */
        void crash(int id) {
            nodes.get(id).crash();
            registries.get(id).stop();
        }

        /** Graceful leave: GOODBYE first, then the same death. */
        void stopGracefully(int id) {
            nodes.get(id).stopGracefully();
            registries.get(id).stop();
        }

        /** Inject a settled RTT on a link — both endpoints, 40 EWMA samples. */
        void injectRtt(int a, int b, long rttMicros) {
            for (int i = 0; i < 40; i++) {
                nodes.get(a).costs().noteRttSample(b, rttMicros);
                nodes.get(b).costs().noteRttSample(a, rttMicros);
            }
        }
    }

    @Test
    void flowNameReachesEveryNodeAsItsOwner() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));

        world.clock.advanceTo(3 * PERIOD);

        assertEquals(Optional.of(3), world.registry(1).serverOf("movie.Mjpeg"));
        assertEquals(Optional.of(3), world.registry(2).serverOf("movie.Mjpeg"));
        assertEquals(Optional.of(3), world.registry(3).serverOf("movie.Mjpeg"),
                "the owner answers its own flows from its own set");
    }

    @Test
    void neighboursLearnTheFlowAtTheFirstAdvertiseRound() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));

        world.clock.advanceTo(PERIOD); // the first tick advertises the view

        assertEquals(Optional.of(3), world.registry(2).serverOf("movie.Mjpeg"),
                "the direct neighbour learns at the first tick");
    }

    @Test
    void twoServersDisjointFlowsBothPropagate() {
        FlowWorld world = new FlowWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Set.of("movie.Mjpeg", "movie2.Mjpeg"),
                        5, Set.of("movie3.Mjpeg", "movie4.Mjpeg")));

        world.clock.advanceTo(4 * PERIOD);

        for (int node = 1; node <= 5; node++) {
            assertEquals(Optional.of(1), world.registry(node).serverOf("movie.Mjpeg"), "node " + node);
            assertEquals(Optional.of(1), world.registry(node).serverOf("movie2.Mjpeg"), "node " + node);
            assertEquals(Optional.of(5), world.registry(node).serverOf("movie3.Mjpeg"), "node " + node);
            assertEquals(Optional.of(5), world.registry(node).serverOf("movie4.Mjpeg"), "node " + node);
        }
    }

    @Test
    void conflictingOwnersResolveToTheNearestServer() {
        FlowWorld world = new FlowWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Set.of("movie.Mjpeg"), 5, Set.of("movie.Mjpeg")));

        world.clock.advanceTo(4 * PERIOD);

        // fiveS2 is the line 1-2-3-4-5 with a 2-4 chord, uniform weights:
        // node 2 is 1 hop from server 1 and 2 from server 5; node 3 is 2
        // hops from both (cost AND length tie -> smallest id); node 4 is
        // 2 hops from server 1 and 1 from server 5.
        assertEquals(Optional.of(1), world.registry(2).serverOf("movie.Mjpeg"), "node 2: 1 hop to 1");
        assertEquals(Optional.of(1), world.registry(3).serverOf("movie.Mjpeg"),
                "node 3: full cost+length tie resolves to the smallest server id");
        assertEquals(Optional.of(5), world.registry(4).serverOf("movie.Mjpeg"), "node 4: 1 hop to 5");
    }

    @Test
    void equalCostConflictResolvesToTheShorterPathBeforeTheId() {
        // Node 3 reaches server 5 in 2 hops (3-4-5) and server 1 in 3 hops
        // (3-2-6-1). Settle the 3-4 and 4-5 links at 1500 µs each so both
        // routes cost exactly 3000 µs: the cost ties, the lengths differ,
        // and the shorter path to server 5 must win BEFORE the id rule
        // (which alone would pick server 1).
        Topology topology = new Topology(Set.of(1, 2, 3, 4, 5, 6), Set.of(1, 5),
                Set.of(new Neighbor(List.of(1, 6)), new Neighbor(List.of(2, 6)),
                        new Neighbor(List.of(2, 3)), new Neighbor(List.of(3, 4)),
                        new Neighbor(List.of(4, 5))));
        FlowWorld world = new FlowWorld(topology,
                Map.of(1, Set.of("movie.Mjpeg"), 5, Set.of("movie.Mjpeg")));
        world.injectRtt(3, 4, 3_000); // one-way cost 1500 µs
        world.injectRtt(4, 5, 3_000); // one-way cost 1500 µs

        world.clock.advanceTo(4 * PERIOD);

        assertEquals(Optional.of(5), world.registry(3).serverOf("movie.Mjpeg"),
                "equal cost, shorter path to 5 wins before the smallest-id rule");
    }

    @Test
    void retiredFlowErasesEverywhereWithinTwoPeriods() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));
        world.clock.advanceTo(3 * PERIOD);
        assertEquals(Optional.of(3), world.registry(1).serverOf("movie.Mjpeg"));

        world.registry(3).replaceOwnFlows(Set.of("movie2.Mjpeg"));
        world.clock.advanceTo(5 * PERIOD);

        assertTrue(world.registry(1).serverOf("movie.Mjpeg").isEmpty(),
                "the neighbour's latest advert REPLACES the previous one wholesale");
        assertTrue(world.registry(2).serverOf("movie.Mjpeg").isEmpty());
        assertEquals(Optional.of(3), world.registry(1).serverOf("movie2.Mjpeg"),
                "the replacement advert carries the new flow");
    }

    @Test
    void serverDeathClearsItsFlowsWithinTheRepairBound() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));
        world.clock.advanceTo(3 * PERIOD);

        world.crash(3); // the silent KillNode
        world.clock.advanceTo(TIMEOUT + 4 * PERIOD);

        assertTrue(world.registry(2).serverOf("movie.Mjpeg").isEmpty(),
                "the neighbour forgets the flow once the liveness timeout clears the dead server");
        assertTrue(world.registry(1).serverOf("movie.Mjpeg").isEmpty(),
                "the routability filter must stop the relay re-announcing it");
    }

    @Test
    void gracefulLeaveClearsTheNeighbourInstantly() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));
        world.clock.advanceTo(3 * PERIOD);

        world.stopGracefully(3); // GOODBYE: synchronous delivery in the fake

        assertTrue(world.registry(2).serverOf("movie.Mjpeg").isEmpty(),
                "GOODBYE clears the dead neighbour's contribution without waiting for the timeout");
        world.clock.advanceTo(6 * PERIOD);
        assertTrue(world.registry(1).serverOf("movie.Mjpeg").isEmpty(),
                "the next advert round carries the erasure one hop further");
    }

    @Test
    void lossyLinksOnlyDelayFlowLearning() {
        FlowWorld world = new FlowWorld(TopologyFixtures.line3(), Map.of(3, Set.of("movie.Mjpeg")));
        world.transport.setAdvertPolicy(1, 2, 0.5, 0, 0, 0);
        world.transport.setAdvertPolicy(2, 3, 0.5, 0, 0, 0);

        boolean learned = false;
        for (int round = 1; round <= 100 && !learned; round++) {
            world.clock.advanceTo(round * 3 * PERIOD);
            learned = world.registry(1).serverOf("movie.Mjpeg").isPresent();
        }
        assertTrue(learned, "a 50% loss rate must only delay learning (periodic state transfer), never prevent it");
    }
}
