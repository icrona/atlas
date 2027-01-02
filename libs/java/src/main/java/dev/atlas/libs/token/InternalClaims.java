package dev.atlas.libs.token;

import java.util.Optional;
import java.util.UUID;

/** What a token that passed every check says. No marketplace means the scope {@code platform}. */
public record InternalClaims(String issuer, String subject, String role, Optional<UUID> marketplaceId) {}
