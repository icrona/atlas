package dev.atlas.payments.archfixture.adapter.out.postgres;

import dev.atlas.payments.archfixture.adapter.out.ledger.SomeClientAdapter;

/** One outbound adapter that imports another. */
public record WrongStoreAdapter(SomeClientAdapter client) {}
