package dev.atlas.payments.adapter.in.grpc;

import dev.atlas.payments.domain.MarketplaceId;
import java.util.Optional;

/** What a token that passed every check says. No marketplace means the scope {@code platform}. */
record TokenIdentity(String issuer, String subject, String role, Optional<MarketplaceId> marketplaceId) {}
