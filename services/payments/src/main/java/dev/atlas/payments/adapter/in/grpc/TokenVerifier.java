package dev.atlas.payments.adapter.in.grpc;

import dev.atlas.libs.token.InternalTokenVerifier;
import dev.atlas.libs.token.TokenRefusedException;
import dev.atlas.payments.domain.MarketplaceId;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Map;

/** The shared token check, for tokens whose audience is payments, in the types of payments. */
public final class TokenVerifier {

    static final String AUDIENCE = "payments";

    private final InternalTokenVerifier verifier;

    /** One public key for each issuer that is known. */
    public TokenVerifier(Map<String, PublicKey> issuerKeys, Clock clock) {
        this.verifier = new InternalTokenVerifier(AUDIENCE, issuerKeys, clock);
    }

    TokenIdentity verify(String token) throws InvalidTokenException {
        try {
            var claims = verifier.verify(token);
            return new TokenIdentity(
                    claims.issuer(),
                    claims.subject(),
                    claims.role(),
                    claims.marketplaceId().map(MarketplaceId::new));
        } catch (TokenRefusedException e) {
            throw new InvalidTokenException(e.getMessage());
        }
    }
}
