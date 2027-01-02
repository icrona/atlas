package dev.atlas.libs.outbox;

/** What the relay cannot read from a row: the record's key and the event's name. The service knows both. */
public record EventEnvelope(String key, String type) {}
