package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: G6 of docs/routing-test-plan.md — the property tests. Every
 * scenario advances in steps asserting ValidPaths on the way, then
 * asserts the PostCondition (against the oracle) within the documented
 * bound: last fault + LIVENESS_TIMEOUT + (diameter+1) x period. The
 * server-death case is the count-to-infinity regression: replace
 * semantics must yield "no route", not stale inflated routes.
 */
class ConvergenceIntegrationTest {

    private static final long TIMEOUT = LivenessService.DEFAULT_TIMEOUT_MILLIS;
    private static final long PERIOD = RoutingNode.DEFAULT_PERIOD_MILLIS;

    @Test
    void coldStartConvergesOnTheLine() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.line3());

        world.advanceToAssertingInvariants(3 * PERIOD);
        world.assertPostCondition();

        assertEquals(Optional.of(new RouteEntry(3, java.util.List.of(1, 2, 3), 4)),
                world.node(1).table().route(3));
    }

    @Test
    void coldStartConvergesOnTheSquareTie() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());

        world.advanceToAssertingInvariants(3 * PERIOD);
        world.assertPostCondition();

        // the genuine tie is resolved by the pid tie-break: via node 2
        assertEquals(java.util.List.of(1, 2, 4), world.node(1).table().route(4).orElseThrow().path());
    }

    @Test
    void serverDeathMeansNoRouteNotCountToInfinity() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.line3());
        world.advanceToAssertingInvariants(3 * PERIOD);

        world.crash(3); // the silent KillNode
        world.advanceToAssertingInvariants(6 * PERIOD + TIMEOUT);

        assertTrue(world.node(1).table().route(3).isEmpty(),
                "a min(old,new) design would keep a stale inflated route forever");
        assertTrue(world.node(2).table().route(3).isEmpty());
        world.assertPostCondition();
    }

    @Test
    void rejoinedNodeRecoversFresh() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.line3());
        world.advanceToAssertingInvariants(3 * PERIOD);
        world.crash(3);
        world.advanceToAssertingInvariants(6 * PERIOD + TIMEOUT);

        world.rejoin(3); // fresh instance, empty memory
        world.advanceToAssertingInvariants(6 * PERIOD + TIMEOUT + 3 * PERIOD);

        assertEquals(java.util.List.of(1, 2, 3), world.node(1).table().route(3).orElseThrow().path());
        world.assertPostCondition();
    }

    @Test
    void gracefulLeaveIsDetectedInstantly() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * PERIOD);

        world.stopGracefully(4); // GOODBYE: no timeout wait
        world.advanceToAssertingInvariants(3 * PERIOD + 2 * PERIOD);

        assertTrue(world.node(1).table().route(4).isEmpty(),
                "GOODBYE detection must not need the 2000ms timeout");
        world.assertPostCondition();
    }

    @Test
    void latencyFaultSwitchesTheRoute() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * PERIOD);
        assertEquals(java.util.List.of(1, 2, 4), world.node(1).table().route(4).orElseThrow().path());

        world.injectRtt(1, 2, 300);            // EdgeFault: the link degrades
        world.setOracleWeight(1, 2, LatencyCostService.MAX_WEIGHT);
        world.advanceToAssertingInvariants(3 * PERIOD + TIMEOUT + 3 * PERIOD);

        assertEquals(java.util.List.of(1, 3, 4), world.node(1).table().route(4).orElseThrow().path(),
                "the route must switch off the degraded link");
        assertEquals(3, world.node(1).table().route(4).orElseThrow().path().get(1),
                "no traffic may flow via the old next hop");
        world.assertPostCondition();
    }

    @Test
    void latencyRestoreSwitchesItBack() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * PERIOD);
        world.injectRtt(1, 2, 300);
        world.setOracleWeight(1, 2, LatencyCostService.MAX_WEIGHT);
        world.advanceToAssertingInvariants(3 * PERIOD + TIMEOUT + 3 * PERIOD);

        world.injectRtt(1, 2, 40);             // HealEdge: the link recovers
        world.setOracleWeight(1, 2, 1);
        world.advanceToAssertingInvariants(3 * PERIOD + TIMEOUT + 6 * PERIOD);

        assertEquals(java.util.List.of(1, 2, 4), world.node(1).table().route(4).orElseThrow().path(),
                "the original route returns");
        world.assertPostCondition();
    }

    @Test
    void relayDeathReroutesAroundIt() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * PERIOD);

        world.crash(2); // a relay on the active route
        world.advanceToAssertingInvariants(3 * PERIOD + TIMEOUT + 3 * PERIOD);

        assertEquals(java.util.List.of(1, 3, 4), world.node(1).table().route(4).orElseThrow().path(),
                "an alternative route must take over");
        world.assertPostCondition();
    }

    @Test
    void twoServersAreIndependent() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.fiveS2());
        world.advanceToAssertingInvariants(5 * PERIOD);

        world.crash(1); // server 1 dies; server 5 must be untouched
        world.advanceToAssertingInvariants(5 * PERIOD + TIMEOUT + 5 * PERIOD);

        assertTrue(world.node(2).table().route(1).isEmpty(), "the dead server's flows lose their route");
        assertEquals(java.util.List.of(2, 4, 5), world.node(2).table().route(5).orElseThrow().path());
        assertEquals(java.util.List.of(5), world.node(5).table().route(5).orElseThrow().path());
        world.assertPostCondition();
    }
}
