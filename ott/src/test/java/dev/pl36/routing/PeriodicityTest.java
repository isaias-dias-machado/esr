package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Purpose: G8 of docs/routing-test-plan.md — the Fairness realization:
 * with zero events the LearnPath tick fires every period and every alive
 * pair exchanges exactly one advert per period; and the converged state
 * is a fixed point — one more period changes nothing (the spec's
 * stuttering steps).
 */
class PeriodicityTest {

    @Test
    void theTimerFiresEveryPeriodWithoutEvents() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.line3());
        world.advanceToAssertingInvariants(3 * RoutingNode.DEFAULT_PERIOD_MILLIS);
        long windowStart = world.clock.nowMillis();
        long advertsBefore = countAdverts(world);

        world.advanceToAssertingInvariants(windowStart + 3 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        // 3 periods x 4 directed alive pairs (1->2, 2->1, 2->3, 3->2), one
        // advert per pair per period, no losses, no extra sends.
        assertEquals(12, countAdverts(world) - advertsBefore,
                "exactly one advert per directed pair per period");
    }

    @Test
    void theConvergedStateIsAFixedPoint() {
        RoutingWorld world = new RoutingWorld(TopologyFixtures.square4());
        world.advanceToAssertingInvariants(3 * RoutingNode.DEFAULT_PERIOD_MILLIS);
        Map<Integer, RouteEntry> before = world.node(1).table().routes();

        world.advanceToAssertingInvariants(4 * RoutingNode.DEFAULT_PERIOD_MILLIS);

        assertEquals(before, world.node(1).table().routes(),
                "a period of LearnPath at the fixed point must change nothing");
    }

    private static long countAdverts(RoutingWorld world) {
        return world.transport.deliveries().stream()
                .filter(delivery -> delivery.message() instanceof RouteAdvert)
                .count();
    }
}
