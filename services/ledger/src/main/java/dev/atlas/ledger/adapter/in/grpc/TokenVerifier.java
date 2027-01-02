package dev.atlas.ledger.adapter.in.grpc;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.atlas.ledger.domain.MarketplaceId;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Checks an internal token (architecture, section 3.2): a JWT signed with EdDSA over Ed25519. Nimbus reads the compact
 * form and the claims; the JDK checks the signature, so that no further cryptography library is needed.
 */
public final class TokenVerifier {

    static final String AUDIENCE = "ledger";
    static final Duration MAX_LIFETIME = Duration.ofSeconds(60);
    /** For clocks that differ between machines (architecture, section 7.2). */
    static final Duration LEEWAY = Duration.ofSeconds(5);

    // A real token is a few hundred characters. Nothing longer is worth parsing.
    private static final int MAX_LENGTH = 4096;
    private static final Pattern ROLE = Pattern.compile("[a-z][a-z_]{0,63}");

    private final Map<String, PublicKey> issuerKeys;
    private final Clock clock;

    /** One public key for each issuer that is known. */
    public TokenVerifier(Map<String, PublicKey> issuerKeys, Clock clock) {
        this.issuerKeys = Map.copyOf(issuerKeys);
        this.clock = clock;
    }

    TokenIdentity verify(String token) throws InvalidTokenException {
        if (token.length() > MAX_LENGTH) {
            throw new InvalidTokenException("The token is too long");
        }
        try {
            // Refuses "alg: none" and an encrypted token.
            var jwt = SignedJWT.parse(token);
            // The algorithm is fixed here. The header does not choose it, and it chooses no key.
            if (!JWSAlgorithm.EdDSA.equals(jwt.getHeader().getAlgorithm())) {
                throw new InvalidTokenException("The algorithm is not EdDSA");
            }
            if (jwt.getHeader().getCriticalParams() != null) {
                throw new InvalidTokenException("The header names an extension that is not understood");
            }
            var claims = jwt.getJWTClaimsSet();
            // The issuer says which key to try. Nothing else it says counts before the signature has passed.
            var issuer = claims.getIssuer();
            var key = issuer == null ? null : issuerKeys.get(issuer);
            if (key == null) {
                throw new InvalidTokenException("The issuer is not known");
            }
            var signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(jwt.getSigningInput());
            if (!signature.verify(jwt.getSignature().decode())) {
                throw new InvalidTokenException("The signature is wrong");
            }
            return check(issuer, claims);
        } catch (ParseException e) {
            throw new InvalidTokenException("The token cannot be read");
        } catch (GeneralSecurityException e) {
            throw new InvalidTokenException("The signature cannot be checked");
        }
    }

    private TokenIdentity check(String issuer, JWTClaimsSet claims) throws ParseException, InvalidTokenException {
        if (!claims.getAudience().equals(List.of(AUDIENCE))) {
            throw new InvalidTokenException("The audience is not " + AUDIENCE);
        }
        if (claims.getIssueTime() == null || claims.getExpirationTime() == null) {
            throw new InvalidTokenException("The issue time or the expiry is missing");
        }
        var issued = claims.getIssueTime().toInstant();
        var expires = claims.getExpirationTime().toInstant();
        var lifetime = Duration.between(issued, expires);
        if (!lifetime.isPositive() || lifetime.compareTo(MAX_LIFETIME) > 0) {
            throw new InvalidTokenException("The lifetime is not above zero and at most " + MAX_LIFETIME);
        }
        Instant now = clock.instant();
        if (!now.isBefore(expires.plus(LEEWAY))) {
            throw new InvalidTokenException("The token has expired");
        }
        var latestStart = now.plus(LEEWAY);
        var notBefore = claims.getNotBeforeTime();
        if (issued.isAfter(latestStart)
                || notBefore != null && notBefore.toInstant().isAfter(latestStart)) {
            throw new InvalidTokenException("The token is not valid yet");
        }
        var subject = claims.getStringClaim("sub");
        if (subject == null || subject.isBlank()) {
            throw new InvalidTokenException("The subject is missing");
        }
        var role = claims.getStringClaim("role");
        if (role == null || !ROLE.matcher(role).matches()) {
            throw new InvalidTokenException("The role is missing or malformed");
        }
        return new TokenIdentity(issuer, subject, role, scope(claims));
    }

    // Exactly one of the two: a marketplace id, or the scope "platform".
    private static Optional<MarketplaceId> scope(JWTClaimsSet claims) throws ParseException, InvalidTokenException {
        boolean scoped = claims.getClaims().containsKey("scope");
        boolean ofMarketplace = claims.getClaims().containsKey("marketplace_id");
        if (scoped == ofMarketplace) {
            throw new InvalidTokenException("A token has a marketplace id or a scope, one of the two");
        }
        if (scoped) {
            if (!"platform".equals(claims.getStringClaim("scope"))) {
                throw new InvalidTokenException("The only scope is platform");
            }
            return Optional.empty();
        }
        var id = claims.getStringClaim("marketplace_id");
        if (id == null) {
            throw new InvalidTokenException("The marketplace id is empty");
        }
        try {
            return Optional.of(MarketplaceId.parse(id));
        } catch (IllegalArgumentException e) {
            throw new InvalidTokenException("The marketplace id is not a UUID");
        }
    }
}
