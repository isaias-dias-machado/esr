package dev.pl36.routing;

import java.util.List;

/**
 * One neighbour's latest belief about one server, as exchanged on the
 * periodic ping — the state-transfer advertisement of the spec's
 * Mensagens refinement.
 *
 * <p>Purpose: carry the FULL current path (not an incremental update), so
 * an advert is idempotent, needs no message id, and a loss or reorder can
 * only delay learning by one round, never corrupt it. An EMPTY path means
 * "no route for this server" — and it must REPLACE any earlier non-empty
 * advert of the same neighbour (freshness is what kills stale routes).</p>
 *
 * <p>Invariants: {@code path} starts at the sender and ends at
 * {@code serverId}, or is empty; {@code cost} is the accumulated weight of
 * {@code path} (0 for the empty path).</p>
 *
 * <p>Failure modes: none at construction; a malformed advert is never
 * stored (FlowTable/RouteComputer validate).</p>
 */
public record RouteAdvert(int serverId, List<Integer> path, long cost) {

    public RouteAdvert {
        path = List.copyOf(path);
    }

    /**
     * Purpose: the "no route" advert for a server — the spec's <<>>.
     */
    public static RouteAdvert noRoute(int serverId) {
        return new RouteAdvert(serverId, List.of(), 0);
    }

    /**
     * Purpose: whether this advert carries a route (vs "no route").
     */
    public boolean hasRoute() {
        return !path.isEmpty();
    }
}
