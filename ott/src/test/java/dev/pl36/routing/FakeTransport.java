package dev.pl36.routing;

import dev.pl36.routing.api.OverlayTransport;
import dev.pl36.routing.api.Scheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The in-JVM overlay transport for tests: synchronous message passing
 * between RoutingNodes plus per-link fault policies (G7).
 *
 * <p>Purpose: deliver HELLO/GOODBYE signals and overlay messages between
 * registered nodes, deterministically. Connection signals are RELIABLE
 * (a TCP connection event is not a datagram); fault policies apply to
 * every OTHER overlay message — RouteAdverts, FlowAdverts and the flow
 * layer's later activation messages alike (the spec's Mensagens
 * refinement covers every overlay message): drop, delay (reordering, via
 * the FakeClock), and duplication, all driven by a SEEDED Random so every
 * fault scenario is reproducible. A send to an unregistered node vanishes
 * (a crashed process is silent).</p>
 *
 * <p>Invariants: one receiver per node id; registration order plus due
 * time fixes delivery order; the delivery log records everything that
 * actually reached a receiver.</p>
 *
 * <p>Failure modes: none — faults are the point; use
 * {@link #deliveries()} to assert what arrived.</p>
 */
public final class FakeTransport implements OverlayTransport {

    /** One message that reached a receiver. */
    public record Delivery(int fromNodeId, int toNodeId, Object message) {
    }

    private record LinkPolicy(double dropProbability, long baseDelayMillis, long jitterMillis,
                              double duplicateProbability) {
    }

    private final Scheduler scheduler;
    private final Random random;
    private final Map<Integer, Receiver> receivers = new HashMap<>();
    private final Map<RoutingOracle.Link, LinkPolicy> policies = new HashMap<>();
    private final List<Delivery> deliveries = new ArrayList<>();

    /**
     * @param scheduler the FakeClock (for delayed deliveries)
     * @param seed      the fault RNG seed — same seed, same fault pattern
     */
    public FakeTransport(Scheduler scheduler, long seed) {
        this.scheduler = scheduler;
        this.random = new Random(seed);
    }

    /**
     * Purpose: make a node reachable (its process is up).
     */
    public void register(int nodeId, Receiver receiver) {
        receivers.put(nodeId, receiver);
    }

    /**
     * Purpose: make a node unreachable (its process died) — sends to it
     * vanish, and it can no longer send.
     */
    public void unregister(int nodeId) {
        receivers.remove(nodeId);
    }

    /**
     * Purpose: whether a node's process is currently registered.
     */
    public boolean isRegistered(int nodeId) {
        return receivers.containsKey(nodeId);
    }

    /**
     * Purpose: connect two registered nodes — BOTH hear the other
     * (a HELLO handshake is bidirectional), reliably.
     */
    public void hello(int fromNodeId, int toNodeId) {
        if (isRegistered(toNodeId)) {
            deliver(fromNodeId, toNodeId, OverlaySignal.HELLO);
        }
        if (isRegistered(fromNodeId)) {
            deliver(toNodeId, fromNodeId, OverlaySignal.HELLO);
        }
    }

    /**
     * Purpose: graceful leave — the neighbour hears GOODBYE instantly,
     * reliably (no timeout wait).
     */
    public void goodbye(int fromNodeId, int toNodeId) {
        if (isRegistered(toNodeId)) {
            deliver(fromNodeId, toNodeId, OverlaySignal.GOODBYE);
        }
    }

    /**
     * Purpose: send one overlay message under the link's fault policy —
     * any message except a connection signal. Delayed copies are
     * scheduled on the FakeClock; the receiver is resolved at delivery
     * time (a target that died mid-flight is silent).
     */
    public void send(int fromNodeId, int toNodeId, Object message) {
        if (message instanceof OverlaySignal) {
            deliver(fromNodeId, toNodeId, message);
            return;
        }
        LinkPolicy policy = policies.get(RoutingOracle.Link.of(fromNodeId, toNodeId));
        if (policy != null && random.nextDouble() < policy.dropProbability()) {
            return; // lost — the next period re-sends everything
        }
        int copies = 1;
        if (policy != null && random.nextDouble() < policy.duplicateProbability()) {
            copies = 2;
        }
        for (int copy = 0; copy < copies; copy++) {
            long delay = 0;
            if (policy != null) {
                delay = policy.baseDelayMillis()
                        + (policy.jitterMillis() <= 0 ? 0 : random.nextLong(policy.jitterMillis() + 1));
            }
            if (delay <= 0) {
                deliver(fromNodeId, toNodeId, message);
            } else {
                scheduler.scheduleOnce(delay, () -> {
                    if (isRegistered(toNodeId)) {
                        deliver(fromNodeId, toNodeId, message);
                    }
                });
            }
        }
    }

    /**
     * Purpose: the per-link fault policy for adverts (G7). Drop and
     * duplicate are probabilities; delay = base + uniform jitter
     * (jitter creates within-link reordering).
     */
    public void setAdvertPolicy(int a, int b, double dropProbability, long baseDelayMillis,
                                long jitterMillis, double duplicateProbability) {
        policies.put(RoutingOracle.Link.of(a, b),
                new LinkPolicy(dropProbability, baseDelayMillis, jitterMillis, duplicateProbability));
    }

    /**
     * Purpose: everything that actually reached a receiver, in order.
     */
    public List<Delivery> deliveries() {
        return List.copyOf(deliveries);
    }

    private void deliver(int fromNodeId, int toNodeId, Object message) {
        Receiver receiver = receivers.get(toNodeId);
        if (receiver == null) {
            return;
        }
        deliveries.add(new Delivery(fromNodeId, toNodeId, message));
        receiver.onMessage(fromNodeId, message);
    }
}
