package dev.atlas.ledger.adapter.in.scheduler;

import dev.atlas.ledger.application.Leadership;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Ticks the jobs. */
public final class JobScheduler implements AutoCloseable {

    /** The names of the threads the jobs run on start with this. */
    public static final String THREAD_PREFIX = "ledger-job-";

    private final List<LeaderJob> jobs;
    private final Duration tick;
    private final Leadership leadership;
    private final ScheduledExecutorService executor;

    public JobScheduler(List<LeaderJob> jobs, Duration tick, Leadership leadership) {
        this.jobs = List.copyOf(jobs);
        this.tick = tick;
        this.leadership = leadership;
        // A thread for each job: one that waits for a lock in the database does not hold up another.
        this.executor = Executors.newScheduledThreadPool(
                jobs.size(), Thread.ofPlatform().name(THREAD_PREFIX, 0).daemon().factory());
    }

    public void start() {
        for (var job : jobs) {
            executor.scheduleAtFixedRate(job::tick, 0, tick.toNanos(), TimeUnit.NANOSECONDS);
        }
    }

    /** Takes no new work, lets a run finish, then gives up the leads. */
    @Override
    public void close() {
        executor.shutdown();
        try {
            // Within the 25 seconds a stopping instance has. A statement of a job is cut off after 5.
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        leadership.giveUp();
    }
}
