package dev.pl36;

import dev.pl36.routing.TopologyFixtures;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.pl36.OverlayWorld.livenessTimeout;
import static dev.pl36.OverlayWorld.period;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The M3 activation suite — the per-flow entries the assignment asks
 * every node to keep ({@code { Flow, Cost, Origin, Destinations, State }}),
 * built and maintained by the FlowForwarder over the verified routing
 * layer. Style follows the routing suite: FakeClock/FakeTransport, exact
 * bounds, no sleeps.
 *
 * <p>Covered properties: activations travel hop-by-hop upstream following
 * the live Origin; a branch point holds ONE entry with several
 * Destinations; leaves cascade upstream and dead destinations are pruned
 * instantly; the client's periodic refresh re-establishes interest on a
 * REROUTED tree (the failover core) and the interest sweep garbage
 * collects state orphaned by reroutes.</p>
 */
class FlowForwarderTest {

    private static final String MOVIE = "movie.Mjpeg";

    @Test
    void activationBuildsTheEntriesAlongTheTree() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(),
                Map.of(3, Set.of(MOVIE)));

        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(2 * period()); // owner learned + first refresh

        // The client's leaf: it wants, but keeps no forwarding state.
        assertTrue(world.forwarder(1).entryFor(MOVIE).isEmpty());
        assertEquals(Set.of(MOVIE), world.forwarder(1).wantedFlows());

        // The relay: Origin is the live parent (3), Cost the live route cost.
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 3,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE));

        // The server: LOCAL origin, the relay as its one destination.
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(3).entryFor(MOVIE));
    }

    @Test
    void wantBeforeTheOwnerAppearsIsRetriedUntilItSucceeds() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(), Map.of());
        world.forwarder(1).want(MOVIE); // no server owns the flow yet
        world.clock.advanceTo(2 * period());
        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(),
                "nothing can activate before an owner exists");

        world.registry(3).replaceOwnFlows(Set.of(MOVIE)); // the server starts serving
        world.clock.advanceTo(5 * period());

        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(3).entryFor(MOVIE),
                "the periodic refresh must activate the flow once the owner is known");
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 3,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE));
    }

    @Test
    void branchPointHoldsOneEntryWithSeveralDestinations() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Set.of(MOVIE)));

        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);
        world.clock.advanceTo(3 * period());

        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 1,
                List.of(3, 4), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE),
                "the branch point replicates to both downstream clients");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(1).entryFor(MOVIE),
                "the shared prefix carries ONE destination, not one per client");
    }

    @Test
    void leaveCascadesUpstreamAndClearsEveryEntry() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(),
                Map.of(3, Set.of(MOVIE)));
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(2 * period());
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(3).entryFor(MOVIE));

        world.forwarder(1).withdraw(MOVIE);
        world.clock.advanceTo(3 * period());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(), "the relay's entry must end");
        assertTrue(world.forwarder(3).entryFor(MOVIE).isEmpty(), "the cascade must reach the server");
        assertTrue(world.forwarder(1).wantedFlows().isEmpty());
    }

    @Test
    void deadDestinationIsPrunedInstantlyAndTheLeaveCascades() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Set.of(MOVIE)));
        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);
        world.clock.advanceTo(3 * period());

        world.crash(4); // silent KillNode of one of the two clients
        world.clock.advanceTo(4 * period() + livenessTimeout());

        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 1,
                List.of(3), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE),
                "the dead client is pruned, the live one keeps the flow");

        world.crash(3); // the last client dies: the branch empties and cascades
        world.clock.advanceTo(8 * period() + 2 * livenessTimeout());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(),
                "the branch point must end its entry when its last destination dies");
        assertTrue(world.forwarder(1).entryFor(MOVIE).isEmpty(),
                "the cascaded leave must stop the server's entry");
    }

    @Test
    void refreshRebuildsTheEntriesOnTheReroutedTree() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.square4(),
                Map.of(4, Set.of(MOVIE)));
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(3 * period());
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE),
                "the tie-break routes the activation via relay 2 first");
        assertTrue(world.forwarder(3).entryFor(MOVIE).isEmpty());

        world.crash(2); // the relay on the active path dies mid-flow
        world.clock.advanceTo(4 * period() + livenessTimeout() + 2 * period());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty());
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(3).entryFor(MOVIE),
                "the client's periodic refresh must walk the new path");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(3))),
                world.forwarder(4).entryFor(MOVIE),
                "the server's destination must move to the new relay");
    }

    @Test
    void sweepGarbageCollectsInterestOrphanedByAReroute() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.square4(),
                Map.of(4, Set.of(MOVIE)));
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(3 * period());
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(4).entryFor(MOVIE));

        // A latency fault flips the client's route away from relay 2 —
        // relay 2's entry is now orphaned (no refresh passes through it).
        world.injectRtt(1, 2, 300);
        world.clock.advanceTo(4 * period());
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(3).entryFor(MOVIE),
                "after the flip the new path is live immediately");

        // The orphan dies with the sweep, cascading its leave upstream —
        // until then the server feeds both relays (bounded duplication).
        world.clock.advanceTo(OverlayWorld.DEFAULT_INTEREST_TIMEOUT_MILLIS + 6 * period());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(),
                "the orphaned entry must be swept, not kept forever");
        assertEquals(Optional.of(new FlowEntry(MOVIE, 2, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(3).entryFor(MOVIE),
                "the live path must survive the sweep untouched");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(3))),
                world.forwarder(4).entryFor(MOVIE),
                "the sweep's cascaded leave must stop the server feeding the orphan");
    }
}
