package dev.pl36.routing.api;

/**
 * The time seam of the routing services: current time plus periodic and
 * one-shot task scheduling.
 *
 * <p>Purpose: keep every service off the wall clock, so tests drive virtual
 * time (FakeClock) and production uses a real scheduler (RealScheduler)
 * without either leaking into the other. The spec's Fairness — every node
 * recomputes infinitely often — is realized as a periodic task on this
 * seam.</p>
 *
 * <p>Invariants: {@link #nowMillis()} never goes backwards; tasks run on
 * the scheduler's own thread, which is the only thread mutating routing
 * state.</p>
 *
 * <p>Failure modes: a task that throws is dropped from the schedule
 * (fail fast, loudly); periods must be positive.</p>
 */
public interface Scheduler {

    /**
     * Purpose: the current time of whatever world this scheduler lives in.
     */
    long nowMillis();

    /**
     * Purpose: run {@code task} every {@code periodMillis}, first run after
     * one period (as ScheduledExecutorService.scheduleAtFixedRate).
     */
    TaskHandle scheduleAtFixedRate(long periodMillis, Runnable task);

    /**
     * Purpose: run {@code task} once, {@code delayMillis} from now.
     */
    TaskHandle scheduleOnce(long delayMillis, Runnable task);

    /** Purpose: stop a scheduled task from running again. */
    interface TaskHandle {
        void cancel();
    }
}
