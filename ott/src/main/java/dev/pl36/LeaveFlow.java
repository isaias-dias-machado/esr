package dev.pl36;

import java.util.Objects;

/**
 * A client's (or a downstream relay's) withdrawal of a previous
 * {@link WantFlow} — in-JVM shape of a {@link MessageType#LEAVE_FLOW}
 * control message.
 *
 * <p>Purpose: travel upstream exactly like the activation, removing the
 * sender from the per-flow Destinations at every hop; when a hop's
 * Destinations become empty it forwards the leave upstream too (cascade),
 * so a fully-withdrawn flow ends with no state anywhere and the server
 * stops its source.</p>
 *
 * <p>Invariants: symmetric to {@link WantFlow}: content-named flow, sender
 * implicit.</p>
 *
 * <p>Failure modes: a lost LeaveFlow only delays deactivation — the
 * interest sweep (FlowForwarder) removes unrefreshed state, and a dead
 * neighbour's destinations are pruned by the liveness listener.</p>
 */
public record LeaveFlow(String flowId) {

    public LeaveFlow {
        Objects.requireNonNull(flowId, "flowId");
        if (flowId.isEmpty()) {
            throw new IllegalArgumentException("flowId must be non-empty");
        }
    }
}
