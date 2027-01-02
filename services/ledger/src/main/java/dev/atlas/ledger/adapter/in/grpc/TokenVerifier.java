package dev.atlas.ledger.adapter.in.grpc;

import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.libs.token.InternalTokenVerifier;
import dev.atlas.libs.token.TokenRefusedException;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Map;

/** The shared token check, for tokens whose audience is the ledger, in the ledger's own types. */
public final class TokenVerifier {

    static final String AUDIENCE = "ledger";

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
