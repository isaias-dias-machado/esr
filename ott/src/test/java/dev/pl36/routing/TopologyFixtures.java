package dev.pl36.routing;

import dev.pl36.scenario.Neighbor;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The test graphs of docs/routing-test-plan.md — deliberately the SAME
 * graphs TLC verified (tlaplus/MC_3nodes, MC_4nodes), so oracle expected
 * values are anchored to the spec, plus one two-server graph for the
 * per-server composition.
 *
 * <p>Purpose: shared fixtures so every test group reasons about identical
 * worlds: LINE3 (1-2-3, server 3), SQUARE4 (square with a genuine tie at
 * node 1, server 4), FIVES2 (two servers 1 and 5, branching at node 2).</p>
 *
 * <p>Invariants: node sets, server sets and edges match the corresponding
 * MC instance; all weights uniform unless a test overrides a link.</p>
 *
 * <p>Failure modes: none — construction is total.</p>
 */
public final class TopologyFixtures {

    private TopologyFixtures() {
    }

    /** 1-2-3 in a line, streamer 3 — the smallest full-check graph (MC_3nodes). */
    public static Topology line3() {
        return new Topology(Set.of(1, 2, 3), Set.of(3),
                Set.of(neighbor(1, 2), neighbor(2, 3)));
    }

    /** Square 1-2-4-3-1, streamer 4 — node 1 has two equal-cost routes (MC_4nodes). */
    public static Topology square4() {
        return new Topology(Set.of(1, 2, 3, 4), Set.of(4),
                Set.of(neighbor(1, 2), neighbor(2, 4), neighbor(4, 3), neighbor(3, 1)));
    }

    /** Servers 1 and 5 on a line with a 2-4 chord — branching at node 2. */
    public static Topology fiveS2() {
        return new Topology(Set.of(1, 2, 3, 4, 5), Set.of(1, 5),
                Set.of(neighbor(1, 2), neighbor(2, 3), neighbor(3, 4), neighbor(4, 5),
                        neighbor(2, 4)));
    }

    /** All links at one weight — the default world before faults. */
    public static Map<RoutingOracle.Link, Integer> uniformWeights(Topology topology) {
        return RoutingOracle.uniformWeights(topology, 1);
    }

    private static Neighbor neighbor(int a, int b) {
        return new Neighbor(List.of(a, b));
    }
}
