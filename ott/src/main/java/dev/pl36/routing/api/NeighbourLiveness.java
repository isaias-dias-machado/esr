package dev.pl36.routing.api;

import java.util.Set;

/**
 * The local view of neighbour liveness — the code-side refinement of the
 * spec's global {@code alive} (see tlaplus/spec.tla, header section
 * "Detetor de falhas").
 *
 * <p>Purpose: answer, for DIRECT neighbours only, the question the routing
 * step asks: "is m alive right now?" The answer comes from local evidence
 * (messages heard, GOODBYE, timeouts), never from global knowledge.</p>
 *
 * <p>Invariants: only declared neighbours are ever reported; a neighbour is
 * alive from the first message heard until a GOODBYE, a connection loss,
 * or silence past the timeout; interior nodes of an offered path are NOT
 * covered by this seam — they are trusted (the documented detector
 * refinement).</p>
 *
 * <p>Failure modes: an unreachable neighbour simply stays down and is never
 * consulted; a partitioned neighbour goes down only after the timeout, so
 * the spec's silent KillNode is detected late but never missed forever.</p>
 */
public interface NeighbourLiveness {

    /**
     * Purpose: whether the direct neighbour is considered alive right now.
     *
     * @param neighbourId a declared neighbour of this node
     * @return true iff heard within the timeout (or since the last
     *         GOODBYE/connection loss)
     */
    boolean isAlive(int neighbourId);

    /**
     * Purpose: when the neighbour was last heard from, for evidence logs.
     *
     * @return wall/virtual millis of the last message, or -1 if never
     */
    long lastHeardFromMillis(int neighbourId);

    /**
     * Purpose: the alive direct neighbours, what the routing step iterates.
     */
    Set<Integer> aliveNeighbours();
}
