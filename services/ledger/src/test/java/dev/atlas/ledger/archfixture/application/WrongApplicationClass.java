package dev.atlas.ledger.archfixture.application;

import dev.atlas.ledger.archfixture.adapter.SomeAdapter;

/** Wrong on purpose: the application must not know an adapter. Only ArchitectureRulesTest reads it. */
public final class WrongApplicationClass {

    private final SomeAdapter adapter = new SomeAdapter();

    public SomeAdapter adapter() {
        return adapter;
    }
}
