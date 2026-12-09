package dev.pl36.routing;

import dev.pl36.scenario.Neighbor;
import dev.pl36.scenario.Node;
import dev.pl36.scenario.NodeRole;
import dev.pl36.scenario.Scenario;

import java.util.HashSet;
import java.util.Set;

/**
 * The static overlay graph: node ids, server (streamer) ids, undirected
 * edges — the code-side counterpart of the spec's CONSTANTS NodeIDs,
 * BlackNodes and Edges (tlaplus/spec.tla).
 *
 * <p>Purpose: one shared, immutable view of the topology for validity
 * checks (is this hop an edge?), neighbour lookup, and the server set;
 * it never changes during a run, by design (link creation/removal is
 * explicitly outside the spec's fault model).</p>
 *
 * <p>Invariants: every edge references declared nodes; edges are treated
 * as undirected everywhere; the sets are immutable copies.</p>
 *
 * <p>Failure modes: {@link #from(Scenario)} trusts the scenario parser's
 * own validation and only mirrors what it declares.</p>
 */
public record Topology(Set<Integer> nodeIds, Set<Integer> servers, Set<Neighbor> edges) {

    public Topology {
        nodeIds = Set.copyOf(nodeIds);
        servers = Set.copyOf(servers);
        edges = Set.copyOf(edges);
    }

    /**
     * Purpose: build the topology view of a parsed scenario.
     */
    public static Topology from(Scenario scenario) {
        Set<Integer> nodeIds = new HashSet<>();
        Set<Integer> servers = new HashSet<>();
        for (Node node : scenario.nodes()) {
            nodeIds.add(node.id());
            if (node.role() == NodeRole.SERVER) {
                servers.add(node.id());
            }
        }
        return new Topology(nodeIds, servers, Set.copyOf(scenario.neighbors()));
    }

    /**
     * Purpose: whether the undirected edge {a, b} exists (the spec's
     * IsEdge).
     */
    public boolean isEdge(int a, int b) {
        for (Neighbor edge : edges) {
            if ((edge.first() == a && edge.second() == b)
                    || (edge.first() == b && edge.second() == a)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Purpose: the direct neighbours of a node (the spec's Neighbours).
     */
    public Set<Integer> neighboursOf(int nodeId) {
        Set<Integer> neighbours = new HashSet<>();
        for (Neighbor edge : edges) {
            if (edge.first() == nodeId) {
                neighbours.add(edge.second());
            } else if (edge.second() == nodeId) {
                neighbours.add(edge.first());
            }
        }
        return neighbours;
    }

    /**
     * Purpose: whether a node is a server/streamer (the spec's BlackNodes).
     */
    public boolean isServer(int nodeId) {
        return servers.contains(nodeId);
    }
}
