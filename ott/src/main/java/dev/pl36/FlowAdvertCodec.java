package dev.pl36;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Objects;

/**
 * The wire encoding of one {@link FlowAdvert} — the payload of a
 * {@link MessageType#ANNOUNCE} control message.
 *
 * <p>Purpose: keep the ANNOUNCE wire format at the composition root, next
 * to the transport adapter (mirroring {@link RouteAdvertCodec}), so the
 * flow layer never learns how its adverts travel: JSON here, records
 * in-JVM. The wire form is a flat JSON object mapping each flow id to its
 * owning server id, e.g. {@code {"movie.Mjpeg":3,"movie2.Mjpeg":6}}.</p>
 *
 * <p>Invariants: a valid payload is a JSON object of non-empty flow-id
 * strings to integer server ids; the empty object is valid (the "no flows"
 * advert).</p>
 *
 * <p>Failure modes: {@link #decode} throws IllegalArgumentException for a
 * malformed payload — a receiver never trusts the wire.</p>
 */
public final class FlowAdvertCodec {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Integer>> FLOW_TO_SERVER = new TypeReference<>() {
    };

    private FlowAdvertCodec() {
    }

    /**
     * Purpose: encode one advert for the ANNOUNCE payload.
     */
    public static String encode(FlowAdvert advert) {
        Objects.requireNonNull(advert, "advert");
        try {
            return JSON.writeValueAsString(advert.flowToServer());
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("cannot encode flow advert: " + advert, failure);
        }
    }

    /**
     * Purpose: decode a received ANNOUNCE payload into the advert.
     *
     * @throws IllegalArgumentException for a malformed payload
     */
    public static FlowAdvert decode(String payload) {
        Objects.requireNonNull(payload, "payload");
        try {
            return new FlowAdvert(JSON.readValue(payload, FLOW_TO_SERVER));
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("malformed ANNOUNCE payload: " + payload, failure);
        }
    }
}
