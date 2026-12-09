package dev.pl36.routing.api;

/**
 * Neighbour up/down events as emitted by the failure-detection service.
 *
 * <p>Purpose: let the routing layer react to detection — drop a dead
 * neighbour's adverts and recompute immediately (GOODBYE = instant
 * detection, stronger than the spec's silent KillNode).</p>
 *
 * <p>Invariants: each transition fires exactly once per neighbour; UP is
 * only emitted for a neighbour that was DOWN, and vice versa.</p>
 *
 * <p>Failure modes: a listener that throws stops event delivery for the
 * remaining listeners (fail fast — the process is in an unknown state).</p>
 */
public interface NeighbourListener {

    /** Why a neighbour went down. */
    enum Reason {
        /** Graceful leave: the neighbour said goodbye. */
        GOODBYE,
        /** The transport connection broke (EOF / reset). */
        CONNECTION_LOST,
        /** Silence past the liveness timeout — the crash case. */
        TIMEOUT
    }

    /**
     * Purpose: a neighbour is (back) up — the spec's JoinNode, fresh: no
     * routes are known for it until its own advertisements arrive.
     */
    void onNeighbourUp(int neighbourId);

    /**
     * Purpose: a neighbour went down — the spec's KillNode, as seen locally.
     */
    void onNeighbourDown(int neighbourId, Reason reason);
}
