package dev.atlas.payments.archfixture.application;

import dev.atlas.payments.archfixture.adapter.SomeAdapter;

/** Wrong on purpose: the application must not know an adapter. Only ArchitectureRulesTest reads it. */
public final class WrongApplicationClass {

    private final SomeAdapter adapter = new SomeAdapter();

    public SomeAdapter adapter() {
        return adapter;
    }
}
