package dev.atlas.payments.archfixture.domain;

import dev.atlas.payments.archfixture.adapter.SomeAdapter;

/** Wrong on purpose: the domain must not know an adapter. Only ArchitectureRulesTest reads it. */
public final class WrongDomainClass {

    private final SomeAdapter adapter = new SomeAdapter();

    public SomeAdapter adapter() {
        return adapter;
    }
}
