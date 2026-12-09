package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: G1 of docs/routing-test-plan.md — the oracle must be right
 * before it can judge anyone. Expected values are the ones TLC verified
 * on the same graphs (MC_3nodes, MC_4nodes): line distances, the pid
 * tie-break, rerouting under a weight fault, the no-route (Infinity)
 * branch when the server is dead, and the shape checks of ValidPaths.
 */
class RoutingOracleTest {

    @Test
    void lineDistancesMatchTheTlcInstance() {
        Topology topology = TopologyFixtures.line3();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);

        assertEquals(OptionalLong.of(0), RoutingOracle.minDistance(3, 3, topology, weights, Set.of(1, 2, 3)));
        assertEquals(OptionalLong.of(1), RoutingOracle.minDistance(2, 3, topology, weights, Set.of(1, 2, 3)));
        assertEquals(OptionalLong.of(2), RoutingOracle.minDistance(1, 3, topology, weights, Set.of(1, 2, 3)));
        assertEquals(Optional.of(List.of(1, 2, 3)),
                RoutingOracle.bestCandidate(1, 3, topology, weights, Set.of(1, 2, 3)));
    }

    @Test
    void tieBreakPicksTheSmallestOfferingPid() {
        Topology topology = TopologyFixtures.square4();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);

        Set<List<Integer>> best = RoutingOracle.bestPaths(1, 4, topology, weights, Set.of(1, 2, 3, 4));
        assertEquals(Set.of(List.of(1, 2, 4), List.of(1, 3, 4)), best);
        assertEquals(Optional.of(List.of(1, 2, 4)),
                RoutingOracle.bestCandidate(1, 4, topology, weights, Set.of(1, 2, 3, 4)));
    }

    @Test
    void weightFaultReroutesAroundTheExpensiveLink() {
        Topology topology = TopologyFixtures.square4();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);
        weights.put(RoutingOracle.Link.of(1, 2), 3); // EdgeFault: weight jumps to MaxWeight

        assertEquals(OptionalLong.of(2), RoutingOracle.minDistance(1, 4, topology, weights, Set.of(1, 2, 3, 4)));
        assertEquals(Optional.of(List.of(1, 3, 4)),
                RoutingOracle.bestCandidate(1, 4, topology, weights, Set.of(1, 2, 3, 4)));
    }

    @Test
    void deadServerMeansNoRouteEverywhere() {
        Topology topology = TopologyFixtures.line3();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);
        Set<Integer> alive = Set.of(1, 2); // the server crashed

        assertEquals(OptionalLong.empty(), RoutingOracle.minDistance(1, 3, topology, weights, alive));
        assertTrue(RoutingOracle.bestPaths(1, 3, topology, weights, alive).isEmpty());
        assertTrue(RoutingOracle.postConditionHolds(1, 3, Optional.empty(), topology, weights, alive));
    }

    @Test
    void disconnectedNodeHasNoRoute() {
        Topology topology = TopologyFixtures.line3();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);
        Set<Integer> alive = Set.of(1, 3); // node 2 dead: 1 is cut off

        assertEquals(OptionalLong.empty(), RoutingOracle.minDistance(1, 3, topology, weights, alive));
    }

    @Test
    void pathWeightSumsCurrentWeights() {
        Topology topology = TopologyFixtures.line3();
        Map<RoutingOracle.Link, Integer> weights = TopologyFixtures.uniformWeights(topology);
        weights.put(RoutingOracle.Link.of(1, 2), 3);

        assertEquals(4, RoutingOracle.pathWeight(List.of(1, 2, 3), weights));
        assertEquals(0, RoutingOracle.pathWeight(List.of(3), weights));
    }

    @Test
    void storedPathValidityRejectsMalformedPaths() {
        Topology topology = TopologyFixtures.line3();

        assertTrue(RoutingOracle.isStoredPathValid(List.of(1, 2, 3), 1, 3, topology));
        assertFalse(RoutingOracle.isStoredPathValid(List.of(1, 3), 1, 3, topology)); // not an edge
        assertFalse(RoutingOracle.isStoredPathValid(List.of(1, 2, 1), 1, 3, topology)); // repeats a node
        assertFalse(RoutingOracle.isStoredPathValid(List.of(2, 3), 1, 3, topology)); // not rooted at self
        assertFalse(RoutingOracle.isStoredPathValid(List.of(1, 2), 1, 3, topology)); // does not end at server
    }
}
