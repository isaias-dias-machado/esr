package dev.pl36.routing;

import dev.pl36.routing.api.Scheduler;

import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Deterministic virtual time for tests — the test-side Scheduler.
 *
 * <p>Purpose: drive every timing-dependent service off the wall clock so
 * convergence bounds are asserted exactly (no sleeps, no flakes). Tasks
 * fire in (due time, registration order) when
 * {@link #advanceTo(long)} passes their due time; periodic tasks
 * reschedule themselves until cancelled.</p>
 *
 * <p>Invariants: time never goes backwards; a task scheduled from inside a
 * running task with a due time at or below the advance target still fires
 * within the same advance; equal due times fire in registration order.</p>
 *
 * <p>Failure modes: a task that throws propagates out of
 * {@code advanceTo} (fail fast) and is not rescheduled.</p>
 */
public final class FakeClock implements Scheduler {

    private record Due(long dueMillis, long sequence, long periodMillis, Recurring owner, Runnable task) {
    }

    /** The cancellation chain of one scheduled task (latest pending run). */
    private static final class Recurring {
        boolean cancelled;
        Due pending;
    }

    private final PriorityQueue<Due> queue = new PriorityQueue<>(
            Comparator.comparingLong(Due::dueMillis).thenComparingLong(Due::sequence));
    private long nowMillis;
    private long nextSequence;

    @Override
    public long nowMillis() {
        return nowMillis;
    }

    @Override
    public TaskHandle scheduleAtFixedRate(long periodMillis, Runnable task) {
        Recurring owner = new Recurring();
        enqueue(nowMillis + periodMillis, periodMillis, owner, task);
        return cancelHandle(owner);
    }

    @Override
    public TaskHandle scheduleOnce(long delayMillis, Runnable task) {
        Recurring owner = new Recurring();
        enqueue(nowMillis + delayMillis, 0, owner, task);
        return cancelHandle(owner);
    }

    private TaskHandle cancelHandle(Recurring owner) {
        return () -> {
            owner.cancelled = true;
            if (owner.pending != null) {
                queue.remove(owner.pending);
            }
        };
    }

    private void enqueue(long dueMillis, long periodMillis, Recurring owner, Runnable task) {
        Due due = new Due(dueMillis, nextSequence++, periodMillis, owner, task);
        owner.pending = due;
        queue.add(due);
    }

    /**
     * Purpose: advance virtual time to {@code targetMillis}, firing every
     * due task in order on the way.
     */
    public void advanceTo(long targetMillis) {
        while (true) {
            Due due = queue.peek();
            if (due == null || due.dueMillis() > targetMillis) {
                break;
            }
            queue.poll();
            nowMillis = due.dueMillis();
            if (!due.owner().cancelled) {
                if (due.periodMillis() > 0) {
                    enqueue(nowMillis + due.periodMillis(), due.periodMillis(), due.owner(), due.task());
                }
                due.task().run();
            }
        }
        nowMillis = Math.max(nowMillis, targetMillis);
    }

    /**
     * Purpose: advance virtual time by {@code deltaMillis}.
     */
    public void advance(long deltaMillis) {
        advanceTo(nowMillis + deltaMillis);
    }
}
