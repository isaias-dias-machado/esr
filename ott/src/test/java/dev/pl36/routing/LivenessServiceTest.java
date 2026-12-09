package dev.pl36.routing;

import dev.pl36.routing.api.NeighbourListener;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: G4 of docs/routing-test-plan.md — the failure-detection seam:
 * GOODBYE and connection loss are instant, the timeout boundary is exact,
 * any message refreshes, a neighbour that comes back is fresh, and every
 * transition fires exactly one event. All on the deterministic FakeClock.
 */
class LivenessServiceTest {

    /** Records "up:id" / "down:id:REASON" lines in order. */
    private static final class RecordingListener implements NeighbourListener {
        final List<String> events = new ArrayList<>();

        @Override
        public void onNeighbourUp(int neighbourId) {
            events.add("up:" + neighbourId);
        }

        @Override
        public void onNeighbourDown(int neighbourId, Reason reason) {
            events.add("down:" + neighbourId + ":" + reason);
        }
    }

    @Test
    void startsDownUntilFirstMessage() {
        FakeClock clock = new FakeClock();
        LivenessService service = new LivenessService(Set.of(2, 3), 2_000, 100, clock);

        assertFalse(service.isAlive(2));
        assertTrue(service.aliveNeighbours().isEmpty());
        assertEquals(-1, service.lastHeardFromMillis(2));
    }

    @Test
    void firstMessageBringsTheNeighbourUpOnce() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2, 3), 2_000, 100, clock);
        service.addListener(listener);

        clock.advanceTo(500);
        service.noteHeard(2);

        assertTrue(service.isAlive(2));
        assertEquals(500, service.lastHeardFromMillis(2));
        assertEquals(List.of("up:2"), listener.events);
    }

    @Test
    void goodbyeIsInstantDown() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);
        service.addListener(listener);
        service.noteHeard(2);

        service.noteGoodbye(2);

        assertFalse(service.isAlive(2));
        assertEquals(List.of("up:2", "down:2:GOODBYE"), listener.events);
    }

    @Test
    void connectionLostIsInstantDown() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);
        service.addListener(listener);
        service.noteHeard(2);

        service.noteConnectionLost(2);

        assertFalse(service.isAlive(2));
        assertEquals(List.of("up:2", "down:2:CONNECTION_LOST"), listener.events);
    }

    @Test
    void timeoutBoundaryIsExact() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);
        service.addListener(listener);
        service.noteHeard(2); // heard at t=0

        clock.advanceTo(1_999);
        assertTrue(service.isAlive(2), "still alive one millis before the timeout");
        assertTrue(listener.events.equals(List.of("up:2")));

        clock.advanceTo(2_000); // the sweep at exactly the timeout
        assertFalse(service.isAlive(2), "declared dead at the timeout");
        assertEquals(List.of("up:2", "down:2:TIMEOUT"), listener.events);
    }

    @Test
    void anyMessageRefreshesTheDeadline() {
        FakeClock clock = new FakeClock();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);

        service.noteHeard(2);          // t = 0
        clock.advanceTo(1_500);
        service.noteHeard(2);          // refreshed: deadline now 3_500

        clock.advanceTo(3_499);
        assertTrue(service.isAlive(2));
        clock.advanceTo(3_500);
        assertFalse(service.isAlive(2));
    }

    @Test
    void neighbourThatReturnsIsUpAgainFresh() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);
        service.addListener(listener);
        service.noteHeard(2);
        clock.advanceTo(2_000); // TIMEOUT down

        clock.advanceTo(4_000);
        service.noteHeard(2);   // JoinNode: back up

        assertTrue(service.isAlive(2));
        assertEquals(4_000, service.lastHeardFromMillis(2));
        assertEquals(List.of("up:2", "down:2:TIMEOUT", "up:2"), listener.events);
    }

    @Test
    void unknownNeighboursAreIgnored() {
        FakeClock clock = new FakeClock();
        RecordingListener listener = new RecordingListener();
        LivenessService service = new LivenessService(Set.of(2), 2_000, 100, clock);
        service.addListener(listener);

        service.noteHeard(99);
        service.noteGoodbye(99);

        assertFalse(service.isAlive(99));
        assertTrue(listener.events.isEmpty());
    }
}
