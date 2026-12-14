package dev.pl36.streaming;

import java.util.HashSet;
import java.util.Set;

/**
 * A {@link FrameHandler} that keeps the console quiet.
 *
 * <p>Purpose: the headless "playback" of the demo and the CLI client — but
 * one line per EVENT, never one line per frame: a single
 * {@code stream started} line when a flow's first frame arrives, and a
 * single {@code stream interrupted} line per sequence gap (the only
 * "the stream stopped" signal the receiving side has — a killed server
 * just goes silent, which the routing-table and flow-entry change logs
 * already show). Stream start/stop on the server side is logged by the
 * flow layer ({@code activation ...} / {@code source stopped: ...}).</p>
 *
 * <p>Invariants: one line per started flow and one per gap at most; the
 * per-flow "started" set is guarded because callbacks arrive on the
 * transport's delivery thread.</p>
 *
 * <p>Failure modes: none — it never throws.</p>
 */
public final class ConsoleFrameHandler implements FrameHandler {

    /** Flows whose first frame was already logged. */
    private final Set<String> startedFlows = new HashSet<>();

    /** {@inheritDoc} — logs only the first frame of each flow. */
    @Override
    public synchronized void onFrame(String flowId, long sequenceNumber, byte[] jpegPayload) {
        if (startedFlows.add(flowId)) {
            System.out.printf("stream started flow=%s seq=%d bytes=%d%n",
                    flowId, sequenceNumber, jpegPayload.length);
        }
    }

    /** {@inheritDoc} — one line per gap, not one per lost frame. */
    @Override
    public synchronized void onGap(String flowId, long expectedSequenceNumber, long receivedSequenceNumber) {
        System.out.printf("stream interrupted flow=%s expected=%d received=%d (lost %d frame(s))%n",
                flowId, expectedSequenceNumber, receivedSequenceNumber,
                receivedSequenceNumber - expectedSequenceNumber);
    }
}
