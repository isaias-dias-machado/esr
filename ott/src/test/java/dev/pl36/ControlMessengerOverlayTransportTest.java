package dev.pl36;

import dev.pl36.net.ControlMessage;
import dev.pl36.net.LoopbackMessenger;
import dev.pl36.net.MessageType;
import dev.pl36.routing.FakeClock;
import dev.pl36.routing.LatencyCostService;
import dev.pl36.routing.LivenessService;
import dev.pl36.routing.RouteAdvert;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: the production OverlayTransport over the in-JVM loopback: a
 * ROUTE_ADVERT is delivered (decoded, probe stripped), its probe is echoed
 * IMMEDIATELY as an RTT sample for the sender, every message and
 * connectivity event refreshes liveness, a broken link is instant down,
 * and foreign control messages (the future flow layer's) pass through.
 */
class ControlMessengerOverlayTransportTest {

    private record NodeSide(LoopbackMessenger messenger, ControlMessengerOverlayTransport transport,
                            LivenessService liveness, LatencyCostService costs,
                            List<Object> received) {
    }

    private NodeSide nodeSide(int id, int other) {
        LoopbackMessenger messenger = new LoopbackMessenger(id);
        LivenessService liveness = new LivenessService(Set.of(other), new FakeClock());
        LatencyCostService costs = new LatencyCostService();
        ControlMessengerOverlayTransport transport = new ControlMessengerOverlayTransport(id, messenger);
        transport.bind(liveness, costs);
        List<Object> received = new ArrayList<>();
        transport.register(id, (from, message) -> received.add(message));
        return new NodeSide(messenger, transport, liveness, costs, received);
    }

    @Test
    void advertIsDeliveredAndItsProbeEchoedAsRtt() {
        NodeSide a = nodeSide(1, 2);
        NodeSide b = nodeSide(2, 1);
        a.messenger().wire(b.messenger());
        a.messenger().start();
        b.messenger().start();

        a.transport().send(1, 2, new RouteAdvert(4, List.of(2, 4), 1));

        assertEquals(List.of(new RouteAdvert(4, List.of(2, 4), 1)), b.received(),
                "the receiver sees the decoded advert, no probe field");
        assertTrue(a.costs().smoothedLatencyMicros(2) >= 0,
                "the immediate echo fed the sender an RTT sample");
        assertTrue(b.liveness().isAlive(1), "the advert refreshes the receiver's liveness");
    }

    @Test
    void brokenLinkIsInstantLivenessDown() {
        NodeSide a = nodeSide(1, 2);
        NodeSide b = nodeSide(2, 1);
        a.messenger().wire(b.messenger());
        a.messenger().start();
        b.messenger().start();
        assertTrue(a.liveness().isAlive(2));
        assertTrue(b.liveness().isAlive(1));

        a.messenger().breakLink(2);

        assertFalse(a.liveness().isAlive(2), "EOF/connection loss is instant down");
        assertFalse(b.liveness().isAlive(1));
    }

    @Test
    void wantFlowDecodesToTheFlowLayerRecordAndRefreshes() {
        NodeSide a = nodeSide(1, 2);
        NodeSide b = nodeSide(2, 1);
        a.messenger().wire(b.messenger());
        a.messenger().start();
        b.messenger().start();

        a.messenger().send(2, new ControlMessage(MessageType.WANT_FLOW, 7, "movie.Mjpeg", "25000"));

        WantFlow passed = (WantFlow) b.received().get(0);
        assertEquals("movie.Mjpeg", passed.flowId(),
                "WANT_FLOW decodes to the flow layer's record, like ROUTE_ADVERT and ANNOUNCE");
        assertTrue(b.liveness().isAlive(1), "any control message refreshes liveness");
    }
}
