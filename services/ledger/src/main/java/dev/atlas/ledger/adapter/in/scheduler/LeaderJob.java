package dev.atlas.ledger.adapter.in.scheduler;

import dev.atlas.ledger.application.Job;
import dev.atlas.ledger.application.Leadership;
import dev.atlas.ledger.application.LedgerOverloadedException;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * One job of one instance. Each tick asks for the lead; the instance that has it runs the work when it is due, and at
 * once when it has just taken the lead. Nothing that goes wrong leaves a tick, because a scheduled task that throws is
 * never run again.
 */
public final class LeaderJob {

    private static final System.Logger log = System.getLogger(LeaderJob.class.getName());

    /** The work of a job. */
    public interface Work {

        void run();

        /** Another instance runs the job now, so what this one last measured is no longer true. */
        default void leadLost() {}
    }

    // The wait after a failed run doubles up to this, so that a job that keeps failing does not fill the log.
    private static final Duration LONGEST_RETRY = Duration.ofMinutes(1);

    private final Job job;
    private final Duration interval;
    private final Duration retry;
    private final Duration slack;
    private final Leadership leadership;
    private final Work work;
    private final JobMetrics metrics;
    private final LongSupplier nanoTime;
    private boolean leading;
    private boolean leadUnknown;
    private long due;

    private Duration nextRetry;

    /**
     * {@code retry} is the wait after a run that failed or was skipped, never longer than {@code interval}. {@code tick}
     * is how often {@link #tick()} is called.
     */
    public LeaderJob(
            Job job,
            Duration interval,
            Duration retry,
            Duration tick,
            Leadership leadership,
            Work work,
            JobMetrics metrics) {
        this(job, interval, retry, tick, leadership, work, metrics, System::nanoTime);
    }

    LeaderJob(
            Job job,
            Duration interval,
            Duration retry,
            Duration tick,
            Leadership leadership,
            Work work,
            JobMetrics metrics,
            LongSupplier nanoTime) {
        this.job = job;
        this.interval = interval;
        this.retry = retry;
        this.nextRetry = retry;
        // A tick that comes a moment early still counts, or the run would slip by a whole tick.
        this.slack = tick.dividedBy(2);
        this.leadership = leadership;
        this.work = work;
        this.metrics = metrics;
        this.nanoTime = nanoTime;
    }

    public synchronized void tick() {
        try {
            if (!leads()) {
                return;
            }
            var now = nanoTime.getAsLong();
            if (now - due + slack.toNanos() < 0) {
                return;
            }
            var wait = interval;
            if (run()) {
                nextRetry = retry;
            } else {
                // A partition that could not be made is not left for an hour.
                wait = shorter(nextRetry, interval);
                nextRetry = shorter(nextRetry.multipliedBy(2), LONGEST_RETRY);
            }
            due = now + wait.toNanos();
        } catch (Throwable e) {
            log.log(Level.ERROR, "The job " + job.label() + " failed", e);
        }
    }

    private boolean leads() {
        boolean now;
        try {
            now = leadership.leads(job);
            leadUnknown = false;
        } catch (RuntimeException e) {
            // Ticks come every few seconds, so only the first of a run of failures is logged.
            if (!leadUnknown) {
                log.log(Level.WARNING, "Cannot ask who leads the job " + job.label(), e);
                leadUnknown = true;
            }
            now = false;
        }
        if (now != leading) {
            leading = now;
            metrics.leaderChanged(job);
            log.log(
                    Level.INFO,
                    (now ? "This instance now leads the job " : "This instance lost the job ") + job.label());
            if (now) {
                due = nanoTime.getAsLong();
            } else {
                work.leadLost();
            }
        }
        return now;
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    /** Whether the run did its work. */
    private boolean run() {
        try {
            work.run();
            return true;
        } catch (LedgerOverloadedException e) {
            // Posting comes first: the run does not queue for a connection beyond the pool's rule.
            metrics.skipped(job);
            log.log(Level.WARNING, "Skipped a run of " + job.label() + ": no database connection was free");
            return false;
        } catch (RuntimeException e) {
            metrics.failed(job);
            log.log(Level.ERROR, "The job " + job.label() + " failed and runs again soon", e);
            return false;
        }
    }
}
