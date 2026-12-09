package dev.pl36.routing;

import dev.pl36.routing.api.Scheduler;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The production Scheduler: real wall clock, a daemon thread pool.
 *
 * <p>Purpose: implement the time seam outside tests. Periodic tasks run
 * on one single-threaded executor, which is the thread that owns all
 * routing state (the FakeClock analogue in production).</p>
 *
 * <p>Invariants: tasks never overlap on this scheduler.</p>
 *
 * <p>Failure modes: a task that throws is caught and logged by the
 * executor's future (periodic schedule-at-fixed-rate semantics: the task
 * is dropped); {@link TaskHandle#cancel()} stops further runs.</p>
 */
public final class RealScheduler implements Scheduler, AutoCloseable {

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ott-routing-scheduler");
        thread.setDaemon(true);
        return thread;
    });

    @Override
    public long nowMillis() {
        return System.currentTimeMillis();
    }

    @Override
    public TaskHandle scheduleAtFixedRate(long periodMillis, Runnable task) {
        var future = executor.scheduleAtFixedRate(task, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    @Override
    public TaskHandle scheduleOnce(long delayMillis, Runnable task) {
        var future = executor.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    /**
     * Purpose: shut the executor down (process teardown).
     */
    @Override
    public void close() {
        executor.shutdownNow();
    }
}
