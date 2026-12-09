package dev.pl36.routing;

import dev.pl36.routing.api.LinkCostService;
import dev.pl36.routing.api.NeighbourLiveness;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: G3 of docs/routing-test-plan.md — the LearnPath step in
 * isolation: min weight across alive neighbours, the pid tie-break,
 * replace-not-min output, the server anchor, no-candidates-is-no-route,
 * and the detector refinement's two sides: a dead DIRECT neighbour on an
 * offered path is rejected here, a dead interior node is TRUSTED (and
 * dies by the documented cascade).
 */
class RouteComputerTest {

    /** A test-fixed liveness view. */
    private record FixedLiveness(Set<Integer> alive) implements NeighbourLiveness {
        @Override
        public boolean isAlive(int neighbourId) {
            return alive.contains(neighbourId);
        }

        @Override
        public long lastHeardFromMillis(int neighbourId) {
            return 0;
        }

        @Override
        public Set<Integer> aliveNeighbours() {
            return alive;
        }
    }

    /** A test-fixed weight view, defaulting to bucket 1. */
    private record FixedCosts(Map<Integer, Integer> weights) implements LinkCostService {
        @Override
        public int weight(int neighbourId) {
            return weights.getOrDefault(neighbourId, 1);
        }

        @Override
        public long smoothedLatencyMillis(int neighbourId) {
            return -1;
        }
    }

    private final Topology square = TopologyFixtures.square4();
    private final NeighbourAdverts adverts = new NeighbourAdverts();
    private final NeighbourLiveness allAlive = new FixedLiveness(Set.of(1, 2, 3, 4));
    private final LinkCostService unitCosts = new FixedCosts(Map.of());

    @Test
    void picksTheMinimumWeightCandidate() {
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 1));  // cost 1 + 1 = 2
        adverts.store(3, new RouteAdvert(4, List.of(3, 4), 2));  // cost 1 + 2 = 3

        assertEquals(Optional.of(new RouteComputer.ComputedRoute(4, List.of(1, 2, 4), 2)),
                RouteComputer.compute(1, 4, square, allAlive, unitCosts, adverts));
    }

    @Test
    void tiesGoToTheSmallestOfferingPid() {
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 1));
        adverts.store(3, new RouteAdvert(4, List.of(3, 4), 1)); // equal cost

        assertEquals(Optional.of(new RouteComputer.ComputedRoute(4, List.of(1, 2, 4), 2)),
                RouteComputer.compute(1, 4, square, allAlive, unitCosts, adverts));
    }

    @Test
    void computesTheWorseAdvertInsteadOfKeepingTheOld() {
        // Replace semantics: the computer has no memory of the old route —
        // only the current adverts count. A min(old,new) design would
        // return nothing here and "keep" the stale better route.
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 5));

        assertEquals(Optional.of(new RouteComputer.ComputedRoute(4, List.of(1, 2, 4), 6)),
                RouteComputer.compute(1, 4, square, allAlive, unitCosts, adverts));
    }

    @Test
    void theServerAnchorsItselfAtCostZero() {
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 1)); // must be ignored: I am the server

        assertEquals(Optional.of(new RouteComputer.ComputedRoute(4, List.of(4), 0)),
                RouteComputer.compute(4, 4, square, allAlive, unitCosts, adverts));
    }

    @Test
    void noCandidatesMeansNoRoute() {
        assertTrue(RouteComputer.compute(1, 4, square, allAlive, unitCosts, adverts).isEmpty());

        adverts.store(2, RouteAdvert.noRoute(4)); // the neighbour explicitly has no route
        assertTrue(RouteComputer.compute(1, 4, square, allAlive, unitCosts, adverts).isEmpty());
    }

    @Test
    void deadOfferingNeighbourIsSkipped() {
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 1));
        NeighbourLiveness threeAliveOnly = new FixedLiveness(Set.of(1, 3, 4));

        assertTrue(RouteComputer.compute(1, 4, square, threeAliveOnly, unitCosts, adverts).isEmpty());
    }

    @Test
    void deadDirectNeighbourInsideAnOfferedPathIsRejected() {
        // FIVES2: node 3 offers [3? no —] node 4 offers its route to server 1
        // through node 2; node 2 is node 3's DIRECT neighbour and dead.
        Topology five = TopologyFixtures.fiveS2();
        adverts.clear(4);
        adverts.store(4, new RouteAdvert(1, List.of(4, 2, 1), 2));
        NeighbourLiveness nodeTwoDead = new FixedLiveness(Set.of(1, 3, 4, 5));

        assertTrue(RouteComputer.compute(3, 1, five, nodeTwoDead, unitCosts, adverts).isEmpty(),
                "a checkable (direct) dead node on the offered path must reject the candidate");
    }

    @Test
    void deadInteriorNodeIsTrustedUntilTheCascade() {
        // SQUARE4: the server 4 is dead but is NOT node 1's direct
        // neighbour — unobservable, so node 2's offered route is trusted.
        adverts.store(2, new RouteAdvert(4, List.of(2, 4), 1));
        NeighbourLiveness serverDead = new FixedLiveness(Set.of(1, 2, 3));

        assertEquals(Optional.of(new RouteComputer.ComputedRoute(4, List.of(1, 2, 4), 2)),
                RouteComputer.compute(1, 4, square, serverDead, unitCosts, adverts),
                "interior liveness is trusted — the documented detector refinement");
    }
}
