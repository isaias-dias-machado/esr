package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Purpose: G9 of docs/routing-test-plan.md — the FlowEntry mapping of
 * the per-server refinement: Origin is the parent (s[2] of the node's
 * own path) and Destinations are the reverse-path children (the alive
 * neighbours whose latest advert routes through this node) — the tree
 * the professor wants in the logs, reshaping within the bound when a
 * relay dies.
 */
class ReversePathTreeTest {

    @Test
    void branchingRelayHasBothChildren() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.fiveS2());
        world.advanceToAssertingInvariants(5 * RoutingNode.DEFAULT_PERIOD_MILLIS);
        world.assertPostCondition();

        // server 1's tree at node 2: parent 1, children 3 and 4 —
        // one copy over each shared link (the assignment's O2 example)
        assertEquals(Optional.of(1), world.node(2).table().originOf(1));
        assertEquals(Set.of(3, 4), world.node(2).destinationsFor(1));
        assertEquals(Set.of(2), world.node(1).destinationsFor(1));
    }

    @Test
    void parentIsTheSecondNodeOfTheStoredPath() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        assertEquals(List.of(1, 2, 4), world.node(1).table().route(4).orElseThrow().path());
        assertEquals(Optional.of(2), world.node(1).table().originOf(4));
        assertEquals(Set.of(2, 3), world.node(4).destinationsFor(4));
    }

    @Test
    void relayDeathReshapesTheTree() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * RoutingNode.DEFAULT_PERIOD_MILLIS);
        assertEquals(Set.of(2, 3), world.node(4).destinationsFor(4)); // before: 2 and 3 route directly to 4

        world.crash(2);
        world.advanceToAssertingInvariants(
                3 * RoutingNode.DEFAULT_PERIOD_MILLIS
                        + LivenessService.DEFAULT_TIMEOUT_MILLIS
                        + 3 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        // after: node 1 re-roots via 3, so it is now 3's child, not 4's
        assertEquals(List.of(1, 3, 4), world.node(1).table().route(4).orElseThrow().path());
        assertEquals(Set.of(3), world.node(4).destinationsFor(4));
        assertEquals(Set.of(1), world.node(3).destinationsFor(4));
        world.assertPostCondition();
    }
}
