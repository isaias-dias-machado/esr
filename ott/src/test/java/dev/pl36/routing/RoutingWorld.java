package dev.pl36.routing;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One deterministic in-JVM overlay world: FakeClock + FakeTransport +
 * one RoutingNode per node of a fixture topology — the shared harness of
 * the integration groups (G6-G9 of docs/routing-test-plan.md).
 *
 * <p>Purpose: build all nodes and start them in id order (the later
 * starter wires each pair), then give the tests: time advancement that
 * asserts the always-invariants (ValidPaths) after EVERY step, the
 * PostCondition assertion against the RoutingOracle, crash/rejoin
 * (the spec's KillNode/JoinNode), and RTT-burst injection for latency
 * faults (EdgeFault/HealEdge as the environment).</p>
 *
 * <p>Invariants: the oracle weights map mirrors the nodes' actual
 * costs — DEFAULT_COST_MICROS (1000 µs) everywhere except where a test
 * injects a latency fault, so the oracle and the implementation agree on
 * the world.</p>
 *
 * <p>Failure modes: assertion failures carry the offending node/server
 * in their message.</p>
 */
final class RoutingWorld {

    final Topology topology;
    final FakeClock clock;
    final FakeTransport transport;

    private final Map<Integer, RoutingNode> nodes = new TreeMap<>();
    private final Set<Integer> crashed = new HashSet<>();
    private final Map<RoutingOracle.Link, Integer> oracleWeights;

    RoutingWorld(Topology topology) {
        this.topology = topology;
        this.clock = new FakeClock();
        this.transport = new FakeTransport(clock, 42);
        this.oracleWeights = RoutingOracle.uniformWeights(topology, LatencyCostService.DEFAULT_COST_MICROS);
        for (int id : sortedIds()) {
            nodes.put(id, new RoutingNode(id, topology, transport, clock));
        }
        for (RoutingNode node : nodes.values()) {
            node.start();
        }
    }

    private List<Integer> sortedIds() {
        return topology.nodeIds().stream().sorted().toList();
    }

    RoutingNode node(int id) {
        return nodes.get(id);
    }

    /** The alive set: everyone except the crashed (the spec's alive). */
    Set<Integer> alive() {
        Set<Integer> alive = new HashSet<>(topology.nodeIds());
        alive.removeAll(crashed);
        return alive;
    }

    /** KillNode: silent death — neighbours detect it via the timeout. */
    void crash(int id) {
        node(id).crash();
        crashed.add(id);
    }

    /** Graceful leave: GOODBYE first (instant detection), then the same death. */
    void stopGracefully(int id) {
        node(id).stopGracefully();
        crashed.add(id);
    }

    /** JoinNode: back FRESH — a new instance with empty state. */
    RoutingNode rejoin(int id) {
        RoutingNode fresh = new RoutingNode(id, topology, transport, clock);
        fresh.start();
        nodes.put(id, fresh);
        crashed.remove(id);
        return fresh;
    }

    Map<RoutingOracle.Link, Integer> weights() {
        return new HashMap<>(oracleWeights);
    }

    /** Set the ORACLE weight of a link in µs (injectRtt syncs it automatically). */
    void setOracleWeight(int a, int b, int weightMicros) {
        oracleWeights.put(RoutingOracle.Link.of(a, b), weightMicros);
    }

    /**
     * Inject an RTT burst on a link — both endpoints, forty samples, enough
     * for the EWMA to settle within ~1 µs: a latency fault (300_000 µs RTT)
     * or a restore (2_000 µs RTT). Afterwards the oracle weight of the
     * link is synced to the endpoints' actual cost, so oracle and
     * implementation always agree on the world.
     */
    void injectRtt(int a, int b, long rttMicros) {
        for (int i = 0; i < 40; i++) {
            if (!crashed.contains(a)) {
                node(a).costs().noteRttSample(b, rttMicros);
            }
            if (!crashed.contains(b)) {
                node(b).costs().noteRttSample(a, rttMicros);
            }
        }
        oracleWeights.put(RoutingOracle.Link.of(a, b), node(a).costs().weight(b));
    }

    /** Advance in 100ms steps, asserting ValidPaths after every step. */
    void advanceToAssertingInvariants(long targetMillis) {
        while (clock.nowMillis() < targetMillis) {
            long next = Math.min(clock.nowMillis() + 100, targetMillis);
            clock.advanceTo(next);
            assertInvariants();
        }
    }

    /** The spec's ValidPaths over every alive node's stored routes. */
    void assertInvariants() {
        for (int id : alive()) {
            for (RouteEntry entry : node(id).table().routes().values()) {
                assertTrue(
                        RoutingOracle.isStoredPathValid(entry.path(), id, entry.serverId(), topology),
                        "node " + id + " stores a malformed route " + entry.path());
            }
        }
    }

    /** The spec's PostCondition for every alive node and every server. */
    void assertPostCondition() {
        for (int id : alive()) {
            for (int server : topology.servers()) {
                var stored = node(id).table().route(server);
                assertTrue(
                        RoutingOracle.postConditionHolds(id, server,
                                stored.map(RouteEntry::path), topology, oracleWeights, alive()),
                        "node " + id + " violates PostCondition for server " + server
                                + ": stored " + stored.map(RouteEntry::path));
            }
        }
    }
}
