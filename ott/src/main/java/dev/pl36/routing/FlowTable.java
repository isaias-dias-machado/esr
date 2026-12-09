package dev.pl36.routing;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * This node's routing table: one {@link RouteEntry} per origin server —
 * the per-(node, server) refinement of the spec's {@code paths[n]}.
 *
 * <p>Purpose: store and expose the node's current best path to each
 * server. Install REPLACES the previous entry unconditionally (the
 * spec's LearnPath: never min(old, new) — improvement-only updates are
 * what make count-to-infinity possible) and upholds the spec's ValidPaths:
 * a stored path is always simple, rooted at this node, ends at its
 * server, and hops only over declared edges.</p>
 *
 * <p>Invariants: every stored entry passed {@link #validate}; an absent
 * entry means "no route" (the spec's <<>>); entries for different
 * servers are independent (the per-server composition).</p>
 *
 * <p>Failure modes: install throws IllegalArgumentException for any
 * malformed path — the store cannot hold an invalid entry, so ValidPaths
 * holds by construction.</p>
 */
public final class FlowTable {

    private final int selfId;
    private final Topology topology;
    private final Map<Integer, RouteEntry> routes = new HashMap<>();

    /**
     * @param selfId   the node this table belongs to
     * @param topology the static overlay graph (for edge validation)
     */
    public FlowTable(int selfId, Topology topology) {
        this.selfId = selfId;
        this.topology = topology;
    }

    /**
     * Purpose: store a route, replacing whatever was stored for that
     * server (the replace semantics).
     *
     * @throws IllegalArgumentException if the entry violates ValidPaths
     */
    public synchronized void install(RouteEntry entry) {
        validate(entry);
        routes.put(entry.serverId(), entry);
    }

    /**
     * Purpose: drop the route for a server — the "no route" state.
     */
    public synchronized void clear(int serverId) {
        routes.remove(serverId);
    }

    /**
     * Purpose: the stored route for a server, or empty (no route).
     */
    public synchronized Optional<RouteEntry> route(int serverId) {
        return Optional.ofNullable(routes.get(serverId));
    }

    /**
     * Purpose: the parent of this node on the route to a server — the
     * first hop after itself, the spec's s[2] — which is the FlowEntry's
     * Origin. Empty for the server's own anchor route (it IS the server).
     */
    public synchronized Optional<Integer> originOf(int serverId) {
        RouteEntry entry = routes.get(serverId);
        if (entry == null || entry.path().size() < 2) {
            return Optional.empty();
        }
        return Optional.of(entry.path().get(1));
    }

    /**
     * Purpose: the servers this node currently holds routes for.
     */
    public synchronized Set<Integer> servers() {
        return Set.copyOf(routes.keySet());
    }

    /**
     * Purpose: an immutable snapshot of all routes, for tests and logs.
     */
    public synchronized Map<Integer, RouteEntry> routes() {
        return Map.copyOf(routes);
    }

    /** The spec's ValidPaths shape, checked at the only write gate. */
    private void validate(RouteEntry entry) {
        List<Integer> path = entry.path();
        if (path.isEmpty()) {
            throw new IllegalArgumentException("empty path is not a route — use clear()");
        }
        if (path.get(0) != selfId) {
            throw new IllegalArgumentException("path must start at self " + selfId + ": " + path);
        }
        if (path.get(path.size() - 1) != entry.serverId()) {
            throw new IllegalArgumentException("path must end at server " + entry.serverId() + ": " + path);
        }
        if (new HashSet<>(path).size() != path.size()) {
            throw new IllegalArgumentException("path repeats a node: " + path);
        }
        for (int i = 0; i + 1 < path.size(); i++) {
            if (!topology.isEdge(path.get(i), path.get(i + 1))) {
                throw new IllegalArgumentException("hop is not an edge: " + path.get(i) + "-" + path.get(i + 1));
            }
        }
        if (entry.cost() < 0) {
            throw new IllegalArgumentException("cost must be non-negative: " + entry.cost());
        }
    }
}
