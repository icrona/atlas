package dev.atlas.libs.token;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

/** Signs the internal token that {@link InternalTokenVerifier} accepts. One token is for one call. */
public final class InternalTokenSigner {

    private final String issuer;
    private final PrivateKey key;
    private final Clock clock;

    public InternalTokenSigner(String issuer, PrivateKey key, Clock clock) {
        this.issuer = issuer;
        this.key = key;
        this.clock = clock;
    }

    /** No marketplace means the scope {@code platform}. */
    public String sign(String audience, String subject, String role, Optional<UUID> marketplaceId) {
        var issued = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .claim("role", role)
                .issueTime(Date.from(issued))
                .expirationTime(Date.from(issued.plus(InternalTokenVerifier.MAX_LIFETIME)));
        marketplaceId.ifPresentOrElse(
                id -> claims.claim("marketplace_id", id.toString()), () -> claims.claim("scope", "platform"));
        var input = new JWSHeader(JWSAlgorithm.EdDSA).toBase64URL() + "."
                + Base64URL.encode(claims.build().toString());
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + Base64URL.encode(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The token cannot be signed", e);
        }
    }
}
