package dev.pl36;

import dev.pl36.routing.RouteAdvert;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Purpose: round-trip the wire encoding of a ROUTE_ADVERT — the advert
 * plus the piggybacked probe timestamp — including the "no route" (empty
 * path) advert, and reject malformed payloads.
 */
class RouteAdvertCodecTest {

    @Test
    void roundTripsAdvertAndProbe() {
        String payload = RouteAdvertCodec.encode(new RouteAdvert(4, List.of(1, 2, 4), 2), 123_456_789L);

        RouteAdvertCodec.Wire wire = RouteAdvertCodec.decode(payload);

        assertEquals(4, wire.server());
        assertEquals(List.of(1, 2, 4), wire.path());
        assertEquals(2, wire.cost());
        assertEquals(123_456_789L, wire.probeNanos());
    }

    @Test
    void roundTripsTheNoRouteAdvert() {
        String payload = RouteAdvertCodec.encode(RouteAdvert.noRoute(3), 0);

        RouteAdvertCodec.Wire wire = RouteAdvertCodec.decode(payload);

        assertEquals(3, wire.server());
        assertEquals(List.of(), wire.path(), "the empty path IS the no-route advert");
        assertEquals(0, wire.cost());
    }

    @Test
    void malformedPayloadIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> RouteAdvertCodec.decode("{not json"));
        assertThrows(IllegalArgumentException.class, () -> RouteAdvertCodec.decode("{\"server\":\"x\"}"));
    }
}
