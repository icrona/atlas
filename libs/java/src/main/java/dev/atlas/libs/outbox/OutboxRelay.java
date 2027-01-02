package dev.atlas.libs.outbox;

import dev.atlas.libs.trace.TraceContexts;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.ObservableLongGauge;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.InvalidRecordException;
import org.apache.kafka.common.errors.RecordBatchTooLargeException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;

/**
 * Publishes an outbox to a topic (system design, "The outbox"). It runs on the leader only. It takes unpublished rows in
 * {@code seq} order, sends them, and marks the rows before the first one that failed. So an event is sent at least once,
 * and in order for its key.
 *
 * <p>A broker error is retried for ever. A row that can never be sent stops the relay at that row, with an error log: it
 * is not skipped and not dead-lettered, because that would hide a fact and break its key's order.
 */
public final class OutboxRelay implements AutoCloseable {

    /** The header with the event's id. */
    public static final String EVENT_ID_HEADER = "atlas-event-id";

    /** The header with the event's name, so that a consumer can skip an event without decoding it. */
    public static final String EVENT_TYPE_HEADER = "atlas-event-type";

    static final int BATCH = 100;

    static final Duration IDLE_WAIT = Duration.ofMillis(200);
    // The wait after a broker or database error doubles between these.
    private static final Duration FIRST_RETRY = Duration.ofMillis(200);
    private static final Duration LONGEST_RETRY = Duration.ofSeconds(5);
    // A row that can never be sent is tried again, but not so often that it fills the log.
    private static final Duration LONGEST_STUCK_RETRY = Duration.ofMinutes(1);
    private static final System.Logger log = System.getLogger(OutboxRelay.class.getName());

    /** What one pass over the outbox did. */
    public enum Pass {
        /** There was nothing to send. */
        IDLE,
        /** Every row that was taken is published. */
        PUBLISHED,
        /** A send failed and is tried again. */
        RETRY,
        /** The first unpublished row can never be sent. */
        STUCK
    }

    /**
     * {@code topic} is where every row goes. {@code leaderRetry} is how long an instance that does not lead waits before
     * it asks again. {@code threadName} names the relay's thread.
     */
    public record Settings(String topic, Duration leaderRetry, String threadName) {}

    /**
     * The lead of the relay's job. {@code leads} takes it or confirms it, and may throw when the database cannot be asked.
     * {@code giveUp} frees it at a stop. {@code changed} is told each time this instance takes or loses it.
     */
    public record Lead(BooleanSupplier leads, Runnable changed, Runnable giveUp) {}

    private record Sent(OutboxRow row, Future<RecordMetadata> acknowledged) {}

    private record Failure(OutboxRow row, Throwable cause, boolean permanent) {}

    private final Settings settings;
    private final OutboxTable table;
    private final Function<OutboxRow, EventEnvelope> envelopes;
    private final Supplier<Producer<String, byte[]>> producers;
    private final Lead lead;
    private final ObservableLongGauge age;
    private final CountDownLatch stopping = new CountDownLatch(1);
    private Thread thread;
    private Producer<String, byte[]> producer;
    // After a failure, until a pass succeeds: each row waits for the one before, so that nothing behind it goes out.
    private boolean oneByOne;
    private boolean leading;
    private boolean leadUnknown;
    // Acknowledged by the broker and not yet marked. Only their mark is tried again: they are never sent again.
    private final List<UUID> unmarked = new ArrayList<>();
    // For the gauge, which another thread reads. With neither, the age is not known.
    private volatile boolean idle;
    private volatile Instant oldest;

    public OutboxRelay(
            Settings settings,
            OutboxTable table,
            Function<OutboxRow, EventEnvelope> envelopes,
            Supplier<Producer<String, byte[]>> producers,
            Lead lead,
            Meter meter) {
        this.settings = settings;
        this.table = table;
        this.envelopes = envelopes;
        this.producers = producers;
        this.lead = lead;
        this.age = meter.gaugeBuilder("atlas_outbox_oldest_unpublished_age_seconds")
                .setDescription(
                        "Age of the oldest outbox row taken to be published; 0 when there is none. The leader only.")
                .ofLongs()
                .buildWithCallback(measurement -> {
                    var written = oldest;
                    if (written != null) {
                        measurement.record(Math.max(
                                0, Duration.between(written, Instant.now()).toSeconds()));
                    } else if (idle) {
                        measurement.record(0);
                    }
                });
    }

    public synchronized void start() {
        if (thread == null && stopping.getCount() > 0) {
            thread = Thread.ofPlatform().name(settings.threadName()).daemon().start(this::run);
        }
    }

    /** Takes no new work, lets the batch in hand finish if it can, then gives up the lead. */
    @Override
    public void close() {
        stopping.countDown();
        Thread running;
        synchronized (this) {
            running = thread;
        }
        if (running != null) {
            try {
                // Within the 25 seconds a stopping instance has.
                if (!running.join(Duration.ofSeconds(5))) {
                    // A send that waits for a broker is cut off. Its rows stay unpublished.
                    running.interrupt();
                    running.join(Duration.ofSeconds(10));
                }
            } catch (InterruptedException e) {
                running.interrupt();
                Thread.currentThread().interrupt();
            }
        }
        closeProducer(Duration.ofSeconds(5));
        lead.giveUp().run();
        age.close();
    }

    private void run() {
        var retry = FIRST_RETRY;
        while (stopping.getCount() > 0) {
            try {
                Duration wait;
                if (!leads()) {
                    wait = settings.leaderRetry();
                } else {
                    var pass = relayOnce();
                    wait = switch (pass) {
                        case PUBLISHED -> Duration.ZERO;
                        case IDLE -> IDLE_WAIT;
                        case RETRY, STUCK -> retry;
                    };
                    var longest = pass == Pass.STUCK ? LONGEST_STUCK_RETRY : LONGEST_RETRY;
                    retry = pass == Pass.RETRY || pass == Pass.STUCK
                            ? shorter(retry.multipliedBy(2), longest)
                            : FIRST_RETRY;
                }
                pause(wait);
            } catch (Throwable e) {
                // Nothing ends the thread but a stop.
                if (stopping.getCount() > 0) {
                    log.log(Level.WARNING, "The outbox relay failed and tries again", e);
                    closeProducer(Duration.ZERO);
                    pause(retry);
                    retry = shorter(retry.multipliedBy(2), LONGEST_RETRY);
                }
            }
        }
    }

    private boolean leads() {
        boolean now;
        try {
            now = lead.leads().getAsBoolean();
            leadUnknown = false;
        } catch (RuntimeException e) {
            // Asked many times a second, so only the first of a run of failures is logged.
            if (!leadUnknown) {
                log.log(Level.WARNING, "Cannot ask who leads the outbox relay", e);
                leadUnknown = true;
            }
            now = false;
        }
        if (now != leading) {
            leading = now;
            if (!now) {
                idle = false;
                oldest = null;
                // Another instance publishes now: nothing this one still holds may follow it.
                closeProducer(Duration.ZERO);
            }
            lead.changed().run();
            log.log(
                    Level.INFO,
                    now ? "This instance now leads the outbox relay" : "This instance lost the outbox relay");
        }
        return now;
    }

    /**
     * One pass: takes a batch, sends it and marks what was acknowledged. The caller has asked for the lead: {@link
     * #start()} does that before each pass, and a pass asks again between the waits inside a batch. A mark that failed is
     * tried again before anything else is taken. Tests call this to step the relay by hand.
     */
    public Pass relayOnce() {
        if (!markAcknowledged()) {
            return Pass.RETRY;
        }
        var rows = table.take(BATCH);
        if (rows.isEmpty()) {
            oldest = null;
            idle = true;
            return Pass.IDLE;
        }
        idle = false;
        oldest = rows.getFirst().writtenAt();
        var published = new ArrayList<UUID>(rows.size());
        var failure = publish(rows, published);
        if (failure != null) {
            // Before the mark: sends still waiting in the producer must not go out after this pass has ended.
            closeProducer(Duration.ZERO);
            // A broker can refuse one record of a batch and fail the others with it, with an error that says nothing
            // about which. One at a time, the row at fault fails alone.
            oneByOne = true;
        }
        unmarked.addAll(published);
        boolean marked = markAcknowledged();
        if (failure == null) {
            // Fewer than taken without a failure: the lead was lost between two rows.
            if (published.size() < rows.size()) {
                return Pass.RETRY;
            }
            oneByOne = false;
            return marked ? Pass.PUBLISHED : Pass.RETRY;
        }
        if (marked) {
            oldest = failure.row().writtenAt();
        }
        var event =
                "event " + failure.row().eventId() + " at seq " + failure.row().seq();
        if (failure.permanent()) {
            log.log(
                    Level.ERROR,
                    "The outbox relay is stopped: the " + event + " can never be sent, and no event after it is sent",
                    failure.cause());
            return marked ? Pass.STUCK : Pass.RETRY;
        }
        log.log(Level.WARNING, "Could not send the " + event + "; the relay tries again", failure.cause());
        return Pass.RETRY;
    }

    // The database may be too busy to take the mark while the rows are already out, so a failed mark is kept.
    private boolean markAcknowledged() {
        if (unmarked.isEmpty()) {
            return true;
        }
        try {
            table.markPublished(List.copyOf(unmarked));
        } catch (RuntimeException e) {
            log.log(
                    Level.WARNING,
                    "Could not mark " + unmarked.size() + " published events; the mark is tried again",
                    e);
            return false;
        }
        unmarked.clear();
        return true;
    }

    /**
     * Sends the rows and adds the ids of those before the first failure to {@code published}. It stops without a failure
     * when the lead is lost.
     */
    private Failure publish(List<OutboxRow> rows, List<UUID> published) {
        var sent = new ArrayList<Sent>(rows.size());
        var keys = new HashSet<String>();
        Failure notSent = null;
        for (var row : rows) {
            EventEnvelope envelope;
            try {
                envelope = envelopes.apply(row);
            } catch (RuntimeException e) {
                // A row that the service cannot read stays unreadable.
                notSent = new Failure(row, e, true);
                break;
            }
            // Two events of one key: the second is sent only when the first is acknowledged, or a failure of the first
            // could let the second overtake it.
            if (oneByOne && !sent.isEmpty() || !keys.add(envelope.key())) {
                var earlier = acknowledged(sent, published);
                if (earlier != null) {
                    return earlier;
                }
                // The wait can be long, and another instance may lead by now.
                if (!leads()) {
                    return null;
                }
                keys.clear();
                keys.add(envelope.key());
            }
            try {
                var acknowledged = send(row, envelope);
                sent.add(new Sent(row, acknowledged));
                // The producer refuses some records at once, a too large one for example. Nothing more is sent then.
                if (acknowledged.state() == Future.State.FAILED) {
                    break;
                }
            } catch (RuntimeException e) {
                notSent = new Failure(row, e, permanent(e));
                break;
            }
        }
        var earlier = acknowledged(sent, published);
        return earlier != null ? earlier : notSent;
    }

    // Waits for each send in order, and empties the list. Stops at the first that failed.
    private Failure acknowledged(List<Sent> sent, List<UUID> published) {
        for (var one : sent) {
            try {
                one.acknowledged().get();
            } catch (ExecutionException e) {
                return new Failure(one.row(), e.getCause(), permanent(e.getCause()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Failure(one.row(), e, false);
            }
            published.add(one.row().eventId());
        }
        sent.clear();
        return null;
    }

    private Future<RecordMetadata> send(OutboxRow row, EventEnvelope envelope) {
        if (producer == null) {
            producer = producers.get();
        }
        var record = new ProducerRecord<>(settings.topic(), envelope.key(), row.payload());
        record.headers()
                .add(EVENT_ID_HEADER, bytes(row.eventId().toString()))
                .add(EVENT_TYPE_HEADER, bytes(envelope.type()));
        // For a JVM without the Java agent. The agent replaces it with its own, which continues the same trace,
        // because the stored context is current while the record is sent.
        if (TraceContexts.isValid(row.traceparent())) {
            record.headers().add(TraceContexts.TRACEPARENT, bytes(row.traceparent()));
        }
        try (var scope = TraceContexts.continuing(row.traceparent()).makeCurrent()) {
            return producer.send(record);
        }
    }

    private static boolean permanent(Throwable cause) {
        return cause instanceof RecordTooLargeException
                || cause instanceof RecordBatchTooLargeException
                || cause instanceof InvalidRecordException
                || cause instanceof SerializationException;
    }

    private void closeProducer(Duration wait) {
        if (producer != null) {
            var closing = producer;
            producer = null;
            // A pending interrupt would make close() throw before it freed anything.
            boolean interrupted = Thread.interrupted();
            try {
                closing.close(wait);
            } catch (RuntimeException e) {
                log.log(Level.DEBUG, "Closing the producer failed", e);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void pause(Duration wait) {
        try {
            stopping.await(wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            // Only close() interrupts, and it has already counted down.
            Thread.currentThread().interrupt();
        }
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
