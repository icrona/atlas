package dev.atlas.ledger.archfixture.adapter.out.postgres;

import dev.atlas.ledger.archfixture.adapter.out.ledger.SomeClientAdapter;

/** One outbound adapter that imports another. */
public record WrongStoreAdapter(SomeClientAdapter client) {}
