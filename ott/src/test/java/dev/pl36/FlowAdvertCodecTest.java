package dev.pl36;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The ANNOUNCE wire format — the flow layer's counterpart of
 * RouteAdvertCodecTest: a round-trip must not lose or invent flows, and a
 * malformed payload must never reach the registry.
 */
class FlowAdvertCodecTest {

    @Test
    void roundTripsAMultiFlowAdvert() {
        FlowAdvert advert = new FlowAdvert(Map.of("movie.Mjpeg", 3, "movie2.Mjpeg", 6));

        FlowAdvert decoded = FlowAdvertCodec.decode(FlowAdvertCodec.encode(advert));

        assertEquals(advert, decoded);
    }

    @Test
    void roundTripsTheEmptyNoFlowsAdvert() {
        FlowAdvert advert = new FlowAdvert(Map.of());

        assertEquals(advert, FlowAdvertCodec.decode(FlowAdvertCodec.encode(advert)));
    }

    @Test
    void malformedPayloadIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> FlowAdvertCodec.decode("{\"movie.Mjpeg\":\"three\"}"));
        assertThrows(IllegalArgumentException.class, () -> FlowAdvertCodec.decode("not json at all"));
    }
}
