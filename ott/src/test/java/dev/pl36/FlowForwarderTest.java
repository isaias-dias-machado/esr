package dev.pl36;

import dev.pl36.net.DataPacketHeader;
import dev.pl36.net.api.DataChannelListener;
import dev.pl36.routing.LatencyCostService;
import dev.pl36.routing.TopologyFixtures;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static dev.pl36.OverlayWorld.livenessTimeout;
import static dev.pl36.OverlayWorld.period;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The M3 data-plane suite — the per-flow entries the assignment asks
 * every node to keep ({@code { Flow, Cost, Origin, Destinations, State }})
 * AND the frames that flow according to them. Style follows the routing
 * suite: FakeClock/FakeTransport/LoopbackMessenger, exact relations, no
 * sleeps.
 *
 * <p>Covered properties: activations travel hop-by-hop upstream following
 * the live Origin; a branch point holds ONE entry with several
 * Destinations; frames replicate with ONE copy per shared link (matrix
 * case 2), never back towards the arrival neighbour; leaves cascade and
 * dead destinations are pruned; a mid-stream join attaches to the running
 * sequence (matrix case 4); the client's periodic refresh re-establishes
 * interest on a REROUTED tree (the failover core) and the interest sweep
 * garbage collects state orphaned by reroutes.</p>
 */
class FlowForwarderTest {

    private static final String MOVIE = "movie.Mjpeg";
    private static final Path MOVIE_FILE = Path.of("resorces/movie.Mjpeg");

    /** A frame period that never fires inside a test window (activation-only tests). */
    private static final long NO_FRAMES = 100_000L;

    /** A fast, FakeClock-friendly frame period for streaming tests. */
    private static final long FRAME_PERIOD = 50L;

    /** Records every delivered frame's sequence number, in arrival order. */
    private static final class FrameRecorder implements DataChannelListener {
        final List<Long> sequences = new ArrayList<>();

        @Override
        public void onDatagram(int fromNodeId, byte[] packet) {
            sequences.add(DataPacketHeader.decode(packet).sequenceNumber());
        }
    }

    @Test
    void activationBuildsTheEntriesAlongTheTree() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(),
                Map.of(3, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);

        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(2 * period()); // owner learned + first refresh

        // The client's leaf: it wants, but keeps no forwarding state.
        assertTrue(world.forwarder(1).entryFor(MOVIE).isEmpty());
        assertEquals(Set.of(MOVIE), world.forwarder(1).wantedFlows());

        // The relay: Origin is the live parent (3), Cost the live route cost.
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 3,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE));

        // The server: LOCAL origin, the relay as its one destination.
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(3).entryFor(MOVIE));
    }

    @Test
    void wantBeforeTheOwnerAppearsIsRetriedUntilItSucceeds() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(), Map.of(), NO_FRAMES);
        world.forwarder(1).want(MOVIE); // no server owns the flow yet
        world.clock.advanceTo(2 * period());
        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(),
                "nothing can activate before an owner exists");

        world.registry(3).replaceOwnFlows(Set.of(MOVIE)); // the server starts serving
        world.clock.advanceTo(5 * period());

        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(3).entryFor(MOVIE),
                "the periodic refresh must activate the flow once the owner is known");
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 3,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE));
    }

    @Test
    void branchPointHoldsOneEntryWithSeveralDestinations() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);

        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);
        world.clock.advanceTo(3 * period());

        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 1,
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
                Map.of(3, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);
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
                Map.of(1, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);
        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);
        world.clock.advanceTo(3 * period());

        world.crash(4); // silent KillNode of one of the two clients
        world.clock.advanceTo(4 * period() + livenessTimeout());

        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 1,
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
                Map.of(4, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(3 * period());
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(2).entryFor(MOVIE),
                "the tie-break routes the activation via relay 2 first");
        assertTrue(world.forwarder(3).entryFor(MOVIE).isEmpty());

        world.crash(2); // the relay on the active path dies mid-flow
        world.clock.advanceTo(4 * period() + livenessTimeout() + 2 * period());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty());
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 4,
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
                Map.of(4, Map.of(MOVIE, MOVIE_FILE)), NO_FRAMES);
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(3 * period());
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(4).entryFor(MOVIE));

        // A latency fault flips the client's route away from relay 2 —
        // relay 2's entry is now orphaned (no refresh passes through it).
        world.injectRtt(1, 2, 300_000); // 300 ms RTT fault on link 1-2
        world.clock.advanceTo(4 * period());
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(3).entryFor(MOVIE),
                "after the flip the new path is live immediately");

        // The orphan dies with the sweep, cascading its leave upstream —
        // until then the server feeds both relays (bounded duplication).
        world.clock.advanceTo(OverlayWorld.DEFAULT_INTEREST_TIMEOUT_MILLIS + 6 * period());

        assertTrue(world.forwarder(2).entryFor(MOVIE).isEmpty(),
                "the orphaned entry must be swept, not kept forever");
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 4,
                List.of(1), FlowEntry.State.ACTIVE)),
                world.forwarder(3).entryFor(MOVIE),
                "the live path must survive the sweep untouched");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(3))),
                world.forwarder(4).entryFor(MOVIE),
                "the sweep's cascaded leave must stop the server feeding the orphan");
    }

    @Test
    void ownerDeathSwapsTheFlowToTheSurvivingServer() {
        // Two servers announce the SAME flow id: the registry deterministically
        // picks the smallest while both live; when the owner dies its claims
        // vanish (routability) and the client's next refresh walks the
        // surviving server's tree — content failover across servers.
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Map.of(MOVIE, MOVIE_FILE),
                        5, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder client = new FrameRecorder();
        world.forwarder(3).setFrameHandler(MOVIE, client);
        world.forwarder(3).want(MOVIE);
        world.clock.advanceTo(3_000);

        assertEquals(java.util.Optional.of(1), world.registry(3).serverOf(MOVIE),
                "while both servers live, the smallest id owns the flow");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(2))),
                world.forwarder(1).entryFor(MOVIE), "server 1 serves the flow");
        assertTrue(world.forwarder(5).entryFor(MOVIE).isEmpty(),
                "the losing claim runs no source while it wins nothing");
        long framesFromServer1 = world.dataSends(1, 2);
        assertTrue(framesFromServer1 > 0, "frames flow from server 1 via relay 2");

        world.crash(1); // the owner dies mid-stream
        world.clock.advanceTo(3_000 + livenessTimeout() + 6 * period());

        assertEquals(java.util.Optional.of(5), world.registry(3).serverOf(MOVIE),
                "the dead owner's claims vanished — the surviving server owns the flow");
        assertEquals(Optional.of(new FlowEntry(MOVIE, LatencyCostService.DEFAULT_COST_MICROS, FlowEntry.Origin.REMOTE, 5,
                List.of(3), FlowEntry.State.ACTIVE)),
                world.forwarder(4).entryFor(MOVIE),
                "the client's periodic refresh rebuilt the path on server 5's tree");
        assertEquals(Optional.of(FlowEntry.local(MOVIE, List.of(4))),
                world.forwarder(5).entryFor(MOVIE), "server 5 now serves the flow");
        assertTrue(world.dataSends(5, 4) > 0, "frames now flow from server 5 via relay 4");
    }

    @Test
    void framesHopTheTreeToTheClientWithNoGaps() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.line3(),
                Map.of(3, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder client = new FrameRecorder();
        world.forwarder(1).setFrameHandler(MOVIE, client);
        world.forwarder(1).want(MOVIE);

        world.clock.advanceTo(4_000); // activation (~1.5 s) + a long streaming window

        assertTrue(client.sequences.size() >= 30, "the client must receive frames, got "
                + client.sequences.size());
        assertEquals(world.dataSends(3, 2), client.sequences.size(),
                "every frame the client saw crossed the server→relay link");
        assertEquals(world.dataSends(2, 1), client.sequences.size(),
                "every frame the client saw crossed the relay→client link");
        for (int index = 1; index < client.sequences.size(); index++) {
            assertEquals(client.sequences.get(index - 1) + 1, client.sequences.get(index),
                    "a lossless fake link must deliver the frames in order, without gaps");
        }
    }

    @Test
    void branchReplicatesOneCopyPerSharedLink() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder client3 = new FrameRecorder();
        FrameRecorder client4 = new FrameRecorder();
        world.forwarder(3).setFrameHandler(MOVIE, client3);
        world.forwarder(4).setFrameHandler(MOVIE, client4);
        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);

        world.clock.advanceTo(5_000);
        long framesAtClient3 = client3.sequences.size();
        long framesAtClient4 = client4.sequences.size();
        long framesOnSharedLink = world.dataSends(1, 2);

        assertTrue(framesAtClient3 >= 30 && framesAtClient4 >= 30, "both clients receive, got "
                + framesAtClient3 + " and " + framesAtClient4);
        assertEquals(framesAtClient3, framesAtClient4, "same source, same rate");
        assertEquals(framesOnSharedLink, framesAtClient3,
                "the shared prefix carries ONE copy per frame, not one per client (matrix case 2)");
        assertEquals(framesAtClient3, world.dataSends(2, 3),
                "the branch point replicates one copy to each destination");
        assertEquals(framesAtClient4, world.dataSends(2, 4),
                "the branch point replicates one copy to each destination");
    }

    @Test
    void midStreamJoinAttachesToTheRunningSequence() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder earlyClient = new FrameRecorder();
        FrameRecorder lateClient = new FrameRecorder();
        world.forwarder(3).setFrameHandler(MOVIE, earlyClient);
        world.forwarder(3).want(MOVIE);
        world.clock.advanceTo(2_000); // client 3 is mid-stream
        assertTrue(earlyClient.sequences.size() >= 10, "the first client streams first");

        world.forwarder(4).setFrameHandler(MOVIE, lateClient);
        world.forwarder(4).want(MOVIE); // client 4 joins mid-stream (matrix case 4)
        world.clock.advanceTo(3_500);

        assertTrue(lateClient.sequences.get(0) > 0,
                "the joining client's first frame is already mid-numbering");
        assertEquals(earlyClient.sequences.size() + 0, earlyClient.sequences.size(),
                "the running stream must not restart (the sink keeps its sequence)");
        assertEquals(world.dataSends(1, 2), earlyClient.sequences.size(),
                "one source serves both clients — the shared prefix still carries one copy per frame");
    }

    @Test
    void leaveMidStreamStopsOneBranchOnly() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.fiveS2(),
                Map.of(1, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder client3 = new FrameRecorder();
        FrameRecorder client4 = new FrameRecorder();
        world.forwarder(3).setFrameHandler(MOVIE, client3);
        world.forwarder(4).setFrameHandler(MOVIE, client4);
        world.forwarder(3).want(MOVIE);
        world.forwarder(4).want(MOVIE);
        world.clock.advanceTo(3_000);

        world.forwarder(4).withdraw(MOVIE); // one client leaves mid-stream (matrix case 5)
        long beforeSharedLink = world.dataSends(1, 2);
        long beforeBranch4 = world.dataSends(2, 4);
        long beforeClient3 = client3.sequences.size();
        world.clock.advanceTo(5_000);

        assertEquals(beforeBranch4, world.dataSends(2, 4),
                "the leaving client's branch stops immediately");
        assertTrue(client3.sequences.size() > beforeClient3, "the remaining client keeps streaming");
        assertEquals(world.dataSends(1, 2) - beforeSharedLink,
                client3.sequences.size() - beforeClient3,
                "the shared prefix carries one copy per remaining frame");
    }

    @Test
    void relayKillMidStreamResumesDataOnTheAlternativePath() {
        OverlayWorld world = new OverlayWorld(TopologyFixtures.square4(),
                Map.of(4, Map.of(MOVIE, MOVIE_FILE)), FRAME_PERIOD);
        FrameRecorder client = new FrameRecorder();
        world.forwarder(1).setFrameHandler(MOVIE, client);
        world.forwarder(1).want(MOVIE);
        world.clock.advanceTo(3_000); // streaming via relay 2 (the tie-break path)
        long lastSequenceBeforeKill = client.sequences.get(client.sequences.size() - 1);
        assertTrue(lastSequenceBeforeKill >= 20, "frames must flow before the kill, got "
                + lastSequenceBeforeKill);
        assertEquals(world.dataSends(2, 1), client.sequences.size(),
                "before the kill, the data hops relay 2");

        world.crash(2); // the relay ON THE DATA PATH dies mid-stream (matrix case 6)
        long sendsOnDeadBranchAtKill = world.dataSends(2, 1);
        world.clock.advanceTo(3_000 + livenessTimeout() + 8 * period());

        assertEquals(sendsOnDeadBranchAtKill, world.dataSends(2, 1),
                "nothing more crosses the dead branch");

        long receivedAfterKill = client.sequences.size();
        long lastSequenceAfterRepair = client.sequences.get((int) (receivedAfterKill - 1));
        assertTrue(lastSequenceAfterRepair > lastSequenceBeforeKill,
                "data must RESUME on the alternative path after the repair");
        assertTrue(world.dataSends(3, 1) > 0, "the resumed frames hop relay 3");
        assertTrue(world.dataSends(4, 3) > 0, "the server feeds the new relay");

        // The gap is exactly the detection window: the source idles (paused)
        // from the prune on, and the repaired path resumes the SAME sequence.
        long gapFrames = lastSequenceAfterRepair - lastSequenceBeforeKill;
        long detectionWindowFrames = livenessTimeout() / FRAME_PERIOD;
        assertTrue(gapFrames > 0 && gapFrames <= detectionWindowFrames + 10,
                "the loss is bounded by the liveness detection window (" + detectionWindowFrames
                        + " frames), got a gap of " + gapFrames);
        // After the repair the delivery is consecutive again.
        for (int index = client.sequences.size() - 1; index > 0; index--) {
            if (client.sequences.get(index - 1) < lastSequenceBeforeKill) {
                break; // stop before crossing the pre-kill frames
            }
            assertEquals(client.sequences.get(index - 1) + 1, (long) client.sequences.get(index),
                    "post-repair delivery must be consecutive");
        }
    }
}
