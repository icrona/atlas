package dev.atlas.ledger.archfixture.adapter.in;

import dev.atlas.ledger.archfixture.adapter.out.SomeOutboundAdapter;

/** Wrong on purpose: an inbound adapter must not know an outbound one. Only ArchitectureRulesTest reads it. */
public final class WrongInboundAdapter {

    private final SomeOutboundAdapter adapter = new SomeOutboundAdapter();

    public SomeOutboundAdapter adapter() {
        return adapter;
    }
}
