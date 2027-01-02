package dev.atlas.ledger.archfixture.adapter.in.scheduler;

import dev.atlas.ledger.archfixture.adapter.in.grpc.SomeInboundAdapter;

/** One driving adapter that reaches into another. */
public record WrongScheduler(SomeInboundAdapter other) {}
