package dev.pl36.routing;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The latest advertisement received from each neighbour, per server — the
 * input side of the routing step.
 *
 * <p>Purpose: hold what neighbours currently believe, so RouteComputer can
 * extend their paths. LATEST WINS, including "no route" adverts: a
 * neighbour that lost its route must erase its earlier non-empty advert,
 * otherwise stale routes would persist forever (count-to-infinity).</p>
 *
 * <p>Invariants: at most one advert per (neighbour, server); clearing a
 * neighbour removes all of its adverts (a rejoining node starts with a
 * clean slate, like the spec's JoinNode freshness).</p>
 *
 * <p>Failure modes: none — malformed content is filtered downstream by
 * RouteComputer's validity checks.</p>
 */
public final class NeighbourAdverts {

    private final Map<Integer, Map<Integer, RouteAdvert>> latest = new HashMap<>();

    /**
     * Purpose: record a neighbour's latest belief for a server, replacing
     * any previous one (freshness overwrites, including over "no route").
     */
    public synchronized void store(int neighbourId, RouteAdvert advert) {
        latest.computeIfAbsent(neighbourId, id -> new HashMap<>()).put(advert.serverId(), advert);
    }

    /**
     * Purpose: the neighbour's latest advert for a server, or empty if it
     * never advertised one.
     */
    public synchronized Optional<RouteAdvert> advert(int neighbourId, int serverId) {
        Map<Integer, RouteAdvert> perServer = latest.get(neighbourId);
        return perServer == null ? Optional.empty() : Optional.ofNullable(perServer.get(serverId));
    }

    /**
     * Purpose: forget everything a neighbour advertised — on neighbour
     * down; a rejoin relearns from its fresh adverts.
     */
    public synchronized void clear(int neighbourId) {
        latest.remove(neighbourId);
    }
}
