package dev.pl36.routing;

import dev.pl36.routing.api.LinkCostService;
import dev.pl36.routing.api.NeighbourLiveness;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The routing step — the code-side form of the spec's LearnPath(n): one
 * node recomputes its best route to ONE server from its neighbours' latest
 * advertisements. Pure: no state, no side effects.
 *
 * <p>Purpose: collect the valid candidates (one-hop extensions of alive
 * neighbours' current paths), take the minimum-cost one, and break ties
 * by the smallest offering neighbour pid — the spec's BestCandidate,
 * deterministic by construction (never CHOOSE-arbitrary). A server
 * anchors itself at cost 0. Costs ACCUMULATE across hops (my link weight
 * + the neighbour's advertised cost), which is the distance-vector
 * refinement of the spec's globally-recomputed PathW: at the fixed point
 * the accumulated cost equals the sum of current weights along the path.</p>
 *
 * <p>Invariants: a candidate is only valid when it is a simple path over
 * declared edges ending at the server AND every DIRECT neighbour of this
 * node on it is alive. Interior liveness is TRUSTED (unobservable — the
 * documented detector refinement): stale interiors are dropped by the
 * cascade, one round per hop.</p>
 *
 * <p>Failure modes: no valid candidates yields empty ("no route") — the
 * honest Infinity branch; a dead neighbour's adverts are never consulted.</p>
 */
public final class RouteComputer {

    /**
     * The computed best route — the LearnPath output for one server.
     */
    public record ComputedRoute(int serverId, List<Integer> path, long cost) {
    }

    private RouteComputer() {
    }

    /**
     * Purpose: the best route from this node to one server, or empty.
     */
    public static Optional<ComputedRoute> compute(int selfId, int serverId, Topology topology,
                                                  NeighbourLiveness liveness, LinkCostService costs,
                                                  NeighbourAdverts adverts) {
        if (selfId == serverId) {
            return Optional.of(new ComputedRoute(serverId, List.of(selfId), 0)); // the black anchor
        }

        ComputedRoute best = null;
        for (int neighbour : topology.neighboursOf(selfId)) {
            if (!liveness.isAlive(neighbour)) {
                continue;
            }
            Optional<RouteAdvert> advert = adverts.advert(neighbour, serverId);
            if (advert.isEmpty() || !advert.get().hasRoute()) {
                continue;
            }
            List<Integer> offered = advert.get().path();
            if (offered.contains(selfId)) {
                continue; // prepending myself would repeat a node
            }
            if (offered.getLast() != serverId) {
                continue; // must end at the server
            }
            if (!consecutiveHopsAreEdges(offered, topology)) {
                continue;
            }
            if (!checkableNodesAreAlive(offered, selfId, topology, liveness)) {
                continue;
            }
            long cost = costs.weight(neighbour) + advert.get().cost();
            int bestOfferer = best == null ? Integer.MAX_VALUE : best.path().get(1);
            if (best == null || cost < best.cost() || (cost == best.cost() && neighbour < bestOfferer)) {
                best = new ComputedRoute(serverId, prepend(selfId, offered), cost);
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean consecutiveHopsAreEdges(List<Integer> path, Topology topology) {
        for (int i = 0; i + 1 < path.size(); i++) {
            if (!topology.isEdge(path.get(i), path.get(i + 1))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The detector refinement in one predicate: alive-check every node of
     * the offered path that this node can actually observe (its direct
     * neighbours); the rest is trusted.
     */
    private static boolean checkableNodesAreAlive(List<Integer> offered, int selfId, Topology topology,
                                                  NeighbourLiveness liveness) {
        for (int node : offered) {
            if (node != selfId && topology.isEdge(selfId, node) && !liveness.isAlive(node)) {
                return false;
            }
        }
        return true;
    }

    private static List<Integer> prepend(int selfId, List<Integer> offered) {
        List<Integer> path = new ArrayList<>(offered.size() + 1);
        path.add(selfId);
        path.addAll(offered);
        return List.copyOf(path);
    }
}
