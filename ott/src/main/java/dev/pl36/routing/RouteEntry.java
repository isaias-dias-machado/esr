package dev.pl36.routing;

import java.util.List;

/**
 * One stored route of this node: the path to one origin server plus its
 * accumulated cost — the code-side shape of a per-(node, server) entry of
 * the spec's {@code paths}.
 *
 * <p>Purpose: the unit the FlowTable stores and the RouteComputer
 * produces. {@code path} is the full path starting at this node and
 * ending at {@code serverId} (full paths, not next hops, so validity is
 * locally checkable — a deliberate spec decision); {@code cost} is the
 * accumulated weight of that path (the spec's PathW).</p>
 *
 * <p>Invariants: enforced at install time by FlowTable (ValidPaths shape);
 * the record itself is just an immutable carrier.</p>
 *
 * <p>Failure modes: construction is total; validation failures surface as
 * IllegalArgumentException from FlowTable.install.</p>
 */
public record RouteEntry(int serverId, List<Integer> path, long cost) {

    public RouteEntry {
        path = List.copyOf(path);
    }
}
