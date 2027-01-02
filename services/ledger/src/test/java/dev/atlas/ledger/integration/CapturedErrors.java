package dev.atlas.ledger.integration;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** The ERROR lines of the scheduled jobs, as they reach {@code java.util.logging}. */
final class CapturedErrors implements AutoCloseable {

    private static final Logger JOBS = Logger.getLogger("dev.atlas.ledger.adapter.in.scheduler");

    final List<String> messages = new CopyOnWriteArrayList<>();

    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
                messages.add(record.getMessage());
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    CapturedErrors() {
        JOBS.addHandler(handler);
    }

    @Override
    public void close() {
        JOBS.removeHandler(handler);
    }
}
