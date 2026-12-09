package dev.pl36.routing;

import dev.pl36.routing.api.NeighbourListener;
import dev.pl36.routing.api.NeighbourLiveness;
import dev.pl36.routing.api.Scheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The failure-detection service: the local, time-bounded view of direct
 * neighbours' liveness — the refinement of the spec's global
 * {@code alive} (spec.tla, header "Detetor de falhas").
 *
 * <p>Purpose: track WHEN each declared neighbour was last heard from and
 * answer {@link NeighbourLiveness}; emit up/down events to listeners.
 * GOODBYE and connection loss mark a neighbour down instantly (stronger
 * than the spec's silent KillNode); silence past the timeout marks it
 * down on the next sweep — the eventually-perfect detector.</p>
 *
 * <p>Invariants: only declared neighbours are tracked; alive is false
 * until the first message; every transition fires exactly one listener
 * event; all state is mutated on the scheduler thread only.</p>
 *
 * <p>Failure modes: a timeout is detected within one sweep period of
 * crossing the deadline; a listener that throws stops delivery (fail
 * fast); unknown neighbour ids are ignored.</p>
 */
public final class LivenessService implements NeighbourLiveness {

    /** Default silence before a silent neighbour is declared dead. */
    public static final long DEFAULT_TIMEOUT_MILLIS = 2_000;

    /** Default deadline-sweep period: a TIMEOUT is found within one sweep of crossing it. */
    public static final long DEFAULT_SWEEP_PERIOD_MILLIS = 100;

    private final Set<Integer> declaredNeighbours;
    private final long timeoutMillis;
    private final Scheduler scheduler;
    private final List<NeighbourListener> listeners = new ArrayList<>();
    private final Map<Integer, Long> lastHeardMillis = new HashMap<>();
    private final Set<Integer> aliveNeighboursState = new HashSet<>();

    /**
     * Purpose: build the service with the default timeout and a 100 ms
     * sweep.
     */
    public LivenessService(Set<Integer> declaredNeighbours, Scheduler scheduler) {
        this(declaredNeighbours, DEFAULT_TIMEOUT_MILLIS, DEFAULT_SWEEP_PERIOD_MILLIS, scheduler);
    }

    /**
     * @param declaredNeighbours the direct neighbours this node declares
     * @param timeoutMillis      silence before TIMEOUT (the crash case)
     * @param sweepPeriodMillis  how often the timeout sweep runs; a
     *                           timeout is detected within one sweep of
     *                           crossing its deadline
     * @param scheduler          the time seam
     */
    public LivenessService(Set<Integer> declaredNeighbours, long timeoutMillis,
                           long sweepPeriodMillis, Scheduler scheduler) {
        this.declaredNeighbours = Set.copyOf(declaredNeighbours);
        this.timeoutMillis = timeoutMillis;
        this.scheduler = scheduler;
        scheduler.scheduleAtFixedRate(sweepPeriodMillis, this::sweep);
    }

    /**
     * Purpose: subscribe to up/down events.
     */
    public void addListener(NeighbourListener listener) {
        listeners.add(listener);
    }

    /**
     * Purpose: any message from a neighbour — KEEPALIVE, advert, HELLO —
     * refreshes its liveness (the periodic message IS the heartbeat).
     */
    public synchronized void noteHeard(int neighbourId) {
        if (!declaredNeighbours.contains(neighbourId)) {
            return;
        }
        lastHeardMillis.put(neighbourId, scheduler.nowMillis());
        if (!aliveNeighboursState.contains(neighbourId)) {
            aliveNeighboursState.add(neighbourId);
            for (NeighbourListener listener : List.copyOf(listeners)) {
                listener.onNeighbourUp(neighbourId);
            }
        }
    }

    /**
     * Purpose: graceful leave — the neighbour said GOODBYE, so down is
     * instant (no timeout wait).
     */
    public synchronized void noteGoodbye(int neighbourId) {
        markDown(neighbourId, NeighbourListener.Reason.GOODBYE);
    }

    /**
     * Purpose: the transport connection broke — down is instant.
     */
    public synchronized void noteConnectionLost(int neighbourId) {
        markDown(neighbourId, NeighbourListener.Reason.CONNECTION_LOST);
    }

    private void markDown(int neighbourId, NeighbourListener.Reason reason) {
        if (!declaredNeighbours.contains(neighbourId)) {
            return;
        }
        if (aliveNeighboursState.remove(neighbourId)) {
            lastHeardMillis.put(neighbourId, scheduler.nowMillis());
            for (NeighbourListener listener : List.copyOf(listeners)) {
                listener.onNeighbourDown(neighbourId, reason);
            }
        }
    }

    private synchronized void sweep() {
        long now = scheduler.nowMillis();
        for (int neighbourId : List.copyOf(aliveNeighboursState)) {
            if (now - lastHeardMillis.get(neighbourId) >= timeoutMillis) {
                markDown(neighbourId, NeighbourListener.Reason.TIMEOUT);
            }
        }
    }

    @Override
    public synchronized boolean isAlive(int neighbourId) {
        return aliveNeighboursState.contains(neighbourId);
    }

    @Override
    public synchronized long lastHeardFromMillis(int neighbourId) {
        return lastHeardMillis.getOrDefault(neighbourId, -1L);
    }

    @Override
    public synchronized Set<Integer> aliveNeighbours() {
        return Set.copyOf(aliveNeighboursState);
    }
}
