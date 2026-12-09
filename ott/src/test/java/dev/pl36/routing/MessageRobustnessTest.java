package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Purpose: G7 of docs/routing-test-plan.md — the Mensagens refinement:
 * loss, reordering and duplication delay learning, never corrupt it.
 * Faults ride the FakeTransport per-link policies with a fixed seed, so
 * every scenario is deterministic. Deliberately NO messageId-dedup
 * tests exist: state-transfer adverts carry no message ids (the
 * divergence from Strategy-1 flooding is report material).
 */
class MessageRobustnessTest {

    @Test
    void advertLossStillConverges() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.line3());
        world.transport.setAdvertPolicy(1, 2, 0.3, 0, 0, 0);
        world.transport.setAdvertPolicy(2, 3, 0.3, 0, 0, 0);

        // a few extra periods beyond the lossless bound absorb the drops
        world.advanceToAssertingInvariants(20 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        world.assertPostCondition();
        assertEquals(List.of(1, 2, 3), world.node(1).table().route(3).orElseThrow().path());
    }

    @Test
    void reorderingNeverCorruptsState() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.transport.setAdvertPolicy(1, 2, 0, 300, 200, 0); // 1<->2 adverts arrive late, out of order

        world.advanceToAssertingInvariants(20 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        // ValidPaths held at every step (asserted by the harness); the final
        // state is the true optimum regardless of the transient staleness.
        world.assertPostCondition();
        assertEquals(List.of(1, 2, 4), world.node(1).table().route(4).orElseThrow().path());
    }

    @Test
    void duplicatedAdvertIsIdempotent() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.transport.setAdvertPolicy(1, 2, 0, 0, 0, 1.0); // every 1<->2 advert arrives twice

        world.advanceToAssertingInvariants(3 * RoutingNode.DEFAULT_PERIOD_MILLIS);
        Map<Integer, RouteEntry> before = world.node(1).table().routes();

        world.advanceToAssertingInvariants(4 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        assertEquals(before, world.node(1).table().routes(),
                "a duplicated state transfer is a no-op");
        world.assertPostCondition();
    }
}
