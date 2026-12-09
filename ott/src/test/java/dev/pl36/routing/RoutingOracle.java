package dev.pl36.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Test-only port of the spec's oracle layer (tlaplus/spec.tla: PathsToBlack,
 * PathW, MinDist, BestPaths, BestCandidate). The judge, never the
 * algorithm: NO src/main code may import this class.
 *
 * <p>Purpose: compute the true shortest paths of a (topology, weights,
 * alive) world so convergence tests can assert the distributed algorithm
 * reached them. Enumerates simple paths by DFS — fine for the tiny test
 * fixtures, deliberately not a production algorithm.</p>
 *
 * <p>Invariants: a usable path (the spec's UsablePath) has every node
 * alive, including the server destination; weights are read from the
 * CURRENT weights map, mirroring the spec's oracle sharing the fault
 * model.</p>
 *
 * <p>Failure modes: unknown links in {@link #pathWeight} yield
 * {@code null} from the map — tests must pass complete weight maps.</p>
 */
public final class RoutingOracle {

    /** An undirected link in canonical order (a &lt; b) — the weights key. */
    public record Link(int a, int b) {
        public Link {
            if (a > b) {
                int smaller = a;
                a = b;
                b = smaller;
            }
        }

        public static Link of(int a, int b) {
            return new Link(a, b);
        }
    }

    private RoutingOracle() {
    }

    /**
     * Purpose: the spec's PathW — the weight of a path under CURRENT
     * weights.
     */
    public static long pathWeight(List<Integer> path, Map<Link, Integer> weights) {
        long total = 0;
        for (int i = 0; i + 1 < path.size(); i++) {
            total += weights.get(new Link(path.get(i), path.get(i + 1)));
        }
        return total;
    }

    /**
     * Purpose: the spec's ValidPaths shape for one stored route — simple,
     * starts at its own node, ends at its server, every hop an edge.
     * (Liveness is NOT checked here: stale routes may contain dead nodes.)
     */
    public static boolean isStoredPathValid(List<Integer> path, int selfId, int serverId, Topology topology) {
        if (path.isEmpty() || path.size() == 1 && path.get(0) != selfId) {
            return false;
        }
        if (path.get(0) != selfId || path.get(path.size() - 1) != serverId) {
            return false;
        }
        if (new HashSet<>(path).size() != path.size()) {
            return false;
        }
        for (int i = 0; i + 1 < path.size(); i++) {
            if (!topology.isEdge(path.get(i), path.get(i + 1))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Purpose: the spec's PathsToBlack — all usable simple paths from
     * {@code from} ending at {@code serverId}, every node on them alive.
     */
    public static Set<List<Integer>> pathsToServer(int from, int serverId, Topology topology, Set<Integer> alive) {
        Set<List<Integer>> found = new HashSet<>();
        if (!alive.contains(from)) {
            return found;
        }
        collectPaths(from, serverId, topology, alive, new ArrayList<>(List.of(from)), found);
        return found;
    }

    private static void collectPaths(int node, int serverId, Topology topology, Set<Integer> alive,
                                     List<Integer> current, Set<List<Integer>> found) {
        if (node == serverId) {
            found.add(List.copyOf(current));
            return;
        }
        if (current.size() > topology.nodeIds().size()) {
            return;
        }
        for (int neighbour : topology.neighboursOf(node)) {
            if (!alive.contains(neighbour) || current.contains(neighbour)) {
                continue;
            }
            current.add(neighbour);
            collectPaths(neighbour, serverId, topology, alive, current, found);
            current.remove(current.size() - 1);
        }
    }

    /**
     * Purpose: the spec's MinDist — empty when the server is unreachable
     * (the Infinity branch of PostCondition).
     */
    public static OptionalLong minDistance(int from, int serverId, Topology topology,
                                           Map<Link, Integer> weights, Set<Integer> alive) {
        Set<List<Integer>> paths = pathsToServer(from, serverId, topology, alive);
        return paths.isEmpty()
                ? OptionalLong.empty()
                : OptionalLong.of(paths.stream().mapToLong(p -> pathWeight(p, weights)).min().orElseThrow());
    }

    /**
     * Purpose: the spec's BestPaths — the minimum-weight usable paths.
     */
    public static Set<List<Integer>> bestPaths(int from, int serverId, Topology topology,
                                               Map<Link, Integer> weights, Set<Integer> alive) {
        Set<List<Integer>> paths = pathsToServer(from, serverId, topology, alive);
        Set<List<Integer>> best = new HashSet<>();
        if (paths.isEmpty()) {
            return best;
        }
        long bestWeight = paths.stream().mapToLong(p -> pathWeight(p, weights)).min().orElseThrow();
        for (List<Integer> path : paths) {
            if (pathWeight(path, weights) == bestWeight) {
                best.add(path);
            }
        }
        return best;
    }

    /**
     * Purpose: the spec's BestCandidate — the best path with the pid
     * tie-break: among equal-weight winners, the one offered by the
     * smallest neighbour pid (path[1]).
     */
    public static Optional<List<Integer>> bestCandidate(int from, int serverId, Topology topology,
                                                        Map<Link, Integer> weights, Set<Integer> alive) {
        return bestPaths(from, serverId, topology, weights, alive).stream()
                .min(Comparator.comparingInt(path -> path.size() == 1 ? Integer.MAX_VALUE : path.get(1)));
    }

    /**
     * Purpose: the spec's PostCondition for one node and server — either
     * the node holds no route and the server is unreachable, or it holds
     * one of the optimal paths.
     */
    public static boolean postConditionHolds(int node, int serverId, Optional<List<Integer>> storedRoute,
                                             Topology topology, Map<Link, Integer> weights, Set<Integer> alive) {
        Set<List<Integer>> best = bestPaths(node, serverId, topology, weights, alive);
        if (best.isEmpty()) {
            return storedRoute.isEmpty();
        }
        return storedRoute.isPresent() && best.contains(storedRoute.get());
    }

    /**
     * Purpose: a full weights map with one bucket per link (the test-world
     * counterpart of the spec's weights variable).
     */
    public static Map<Link, Integer> uniformWeights(Topology topology, int weight) {
        Map<Link, Integer> weights = new HashMap<>();
        for (var edge : topology.edges()) {
            weights.put(new Link(edge.first(), edge.second()), weight);
        }
        return weights;
    }
}
