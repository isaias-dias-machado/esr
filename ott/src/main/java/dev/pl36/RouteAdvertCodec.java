package dev.pl36;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pl36.routing.RouteAdvert;

import java.util.List;
import java.util.Objects;

/**
 * The wire encoding of one {@link RouteAdvert} plus the piggybacked probe
 * timestamp — the payload of a {@link MessageType#ROUTE_ADVERT} control
 * message.
 *
 * <p>Purpose: keep the wire format at the composition root, next to the
 * transport adapter, so the routing layer never learns how its adverts
 * travel (JSON here, records in-JVM). The probe timestamp travels ONLY on
 * the wire: the routing layer's RouteAdvert carries no timing, the
 * adapter strips it and echoes it back.</p>
 *
 * <p>Invariants: a valid payload is a JSON object with exactly
 * {@code server} (int), {@code path} (list of ints, possibly empty — the
 * "no route" advert), {@code cost} (long, 0 for no-route) and
 * {@code probe} (long nanos).</p>
 *
 * <p>Failure modes: {@link #decode} throws IllegalArgumentException for a
 * malformed payload — a receiver never trusts the wire.</p>
 */
public final class RouteAdvertCodec {

    /** The decoded wire form: the advert plus the piggybacked probe nanos. */
    public record Wire(int server, List<Integer> path, long cost, long probeNanos) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private RouteAdvertCodec() {
    }

    /**
     * Purpose: encode one advert with the sender's probe timestamp.
     */
    public static String encode(RouteAdvert advert, long probeNanos) {
        Objects.requireNonNull(advert, "advert");
        try {
            return JSON.writeValueAsString(
                    new Wire(advert.serverId(), advert.path(), advert.cost(), probeNanos));
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("cannot encode advert: " + advert, failure);
        }
    }

    /**
     * Purpose: decode a received payload into the advert plus its probe.
     *
     * @throws IllegalArgumentException for a malformed payload
     */
    public static Wire decode(String payload) {
        Objects.requireNonNull(payload, "payload");
        try {
            return JSON.readValue(payload, Wire.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("malformed ROUTE_ADVERT payload: " + payload, failure);
        }
    }
}
