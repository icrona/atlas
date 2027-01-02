package dev.atlas.payments.archfixture.adapter.in.scheduler;

import dev.atlas.payments.archfixture.adapter.in.grpc.SomeInboundAdapter;

/** One driving adapter that reaches into another. */
public record WrongScheduler(SomeInboundAdapter other) {}
