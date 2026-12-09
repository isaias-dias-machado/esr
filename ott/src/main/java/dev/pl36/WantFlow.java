package dev.pl36;

import java.util.Objects;

/**
 * A client's (or a downstream relay's) request to receive a flow — the
 * activation message of the M3 data plane, in-JVM shape of a
 * {@link MessageType#WANT_FLOW} control message.
 *
 * <p>Purpose: travel ONE hop upstream at a time (each node forwards it to
 * its CURRENT parent towards the owning server, following the assignment's
 * "each activation is forwarded following the Origin field of the route"),
 * flipping the per-flow entry active along the way. The client re-sends
 * it every refresh period — idempotent upstream, and the mechanism by
 * which interest re-establishes itself on a REROUTED tree after a
 * failure.</p>
 *
 * <p>Invariants: {@code flowId} names content, never a server; the sender
 * is implicit (the neighbour the message arrived from).</p>
 *
 * <p>Failure modes: a lost WantFlow only delays activation by one refresh
 * period; an activation for a flow with no known owner is ignored and
 * retried by the client's next refresh.</p>
 */
public record WantFlow(String flowId) {

    public WantFlow {
        Objects.requireNonNull(flowId, "flowId");
        if (flowId.isEmpty()) {
            throw new IllegalArgumentException("flowId must be non-empty");
        }
    }
}
