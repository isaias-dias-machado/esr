package dev.pl36.routing;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Purpose: G2 of docs/routing-test-plan.md — the store upholds the spec's
 * ValidPaths and TypeOK: a malformed path can never be stored (the write
 * gate), "no route" round-trips, entries are replaced (never min'd), and
 * per-server entries are isolated.
 */
class FlowTableTest {

    private final Topology topology = TopologyFixtures.square4();
    private final FlowTable table = new FlowTable(1, topology);

    @Test
    void installsAndReturnsAValidRoute() {
        RouteEntry entry = new RouteEntry(4, List.of(1, 2, 4), 2);

        table.install(entry);

        assertEquals(Optional.of(entry), table.route(4));
        assertEquals(Optional.of(2), table.originOf(4));
        assertEquals(Map.of(4, entry), table.routes());
    }

    @Test
    void installReplacesNeverMins() {
        table.install(new RouteEntry(4, List.of(1, 2, 4), 2));

        RouteEntry worse = new RouteEntry(4, List.of(1, 3, 4), 5);
        table.install(worse); // the spec's LearnPath: full replace

        assertEquals(Optional.of(worse), table.route(4), "a worse new route must replace the better old one");
    }

    @Test
    void neverStoresPathNotRootedAtSelf() {
        assertThrows(IllegalArgumentException.class,
                () -> table.install(new RouteEntry(4, List.of(2, 4), 1)));
    }

    @Test
    void neverStoresAPathThatRepeatsANode() {
        assertThrows(IllegalArgumentException.class,
                () -> table.install(new RouteEntry(4, List.of(1, 2, 1, 3, 4), 3)));
    }

    @Test
    void neverStoresAHopThatIsNotAnEdge() {
        Topology line = TopologyFixtures.line3();
        FlowTable lineTable = new FlowTable(1, line);

        assertThrows(IllegalArgumentException.class,
                () -> lineTable.install(new RouteEntry(3, List.of(1, 3), 1)));
    }

    @Test
    void neverStoresAPathNotEndingAtItsServer() {
        assertThrows(IllegalArgumentException.class,
                () -> table.install(new RouteEntry(4, List.of(1, 2), 1)));
    }

    @Test
    void neverStoresANegativeCost() {
        assertThrows(IllegalArgumentException.class,
                () -> table.install(new RouteEntry(4, List.of(1, 2, 4), -1)));
    }

    @Test
    void noRouteRoundTripsThroughClear() {
        table.install(new RouteEntry(4, List.of(1, 2, 4), 2));

        table.clear(4);

        assertTrue(table.route(4).isEmpty());
        assertTrue(table.servers().isEmpty());
        assertTrue(table.originOf(4).isEmpty());
    }

    @Test
    void perServerEntriesAreIsolated() {
        table.install(new RouteEntry(4, List.of(1, 2, 4), 2));
        table.install(new RouteEntry(2, List.of(1, 2), 1));

        table.clear(4);

        assertEquals(Optional.of(new RouteEntry(2, List.of(1, 2), 1)), table.route(2));
        assertTrue(table.route(4).isEmpty());
    }
}
