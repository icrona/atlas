package dev.atlas.payments.archfixture.adapter.in;

import dev.atlas.payments.archfixture.adapter.out.SomeOutboundAdapter;

/** Wrong on purpose: an inbound adapter must not know an outbound one. Only ArchitectureRulesTest reads it. */
public final class WrongInboundAdapter {

    private final SomeOutboundAdapter adapter = new SomeOutboundAdapter();

    public SomeOutboundAdapter adapter() {
        return adapter;
    }
}
