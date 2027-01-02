package dev.atlas.libs.token;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Checks an internal token (architecture, section 3.2): a JWT signed with EdDSA over Ed25519. Nimbus reads the compact
 * form and the claims; the JDK checks the signature, so that no further cryptography library is needed. The service
 * says who it is and whose keys it trusts. Who may do what is the service's own rule.
 */
public final class InternalTokenVerifier {

    public static final Duration MAX_LIFETIME = Duration.ofSeconds(60);
    /** For clocks that differ between machines (architecture, section 7.2). */
    public static final Duration LEEWAY = Duration.ofSeconds(5);

    // A real token is a few hundred characters. Nothing longer is worth parsing.
    private static final int MAX_LENGTH = 4096;
    private static final Pattern ROLE = Pattern.compile("[a-z][a-z_]{0,63}");
    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]+");
    // The last second of the year 9999.
    private static final long LAST_SECOND = 253_402_300_799L;

    // UUID.fromString also accepts shortened forms such as "1-1-1-1-1".
    private static final Pattern UUID_FORM =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final String audience;
    private final Map<String, PublicKey> issuerKeys;
    private final Clock clock;

    /** {@code audience} is the receiving service. One public key for each issuer that is known. */
    public InternalTokenVerifier(String audience, Map<String, PublicKey> issuerKeys, Clock clock) {
        this.audience = audience;
        this.issuerKeys = Map.copyOf(issuerKeys);
        this.clock = clock;
    }

    public InternalClaims verify(String token) throws TokenRefusedException {
        if (token.length() > MAX_LENGTH) {
            throw new TokenRefusedException("The token is too long");
        }
        requireCompactForm(token);
        try {
            return read(token);
        } catch (ParseException e) {
            throw new TokenRefusedException("The token cannot be read");
        } catch (GeneralSecurityException e) {
            throw new TokenRefusedException("The signature cannot be checked");
        } catch (RuntimeException e) {
            // Input from outside can make the parser fail in ways it does not declare. Each is a bad token.
            throw new TokenRefusedException("The token cannot be read");
        }
    }

    // Three parts of unpadded base64url, each written the one way its bytes can be written. The parser skips what it
    // does not know, so one token could otherwise be written in many ways.
    private static void requireCompactForm(String token) throws TokenRefusedException {
        var parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw new TokenRefusedException("The token does not have three parts");
        }
        for (var part : parts) {
            if (!BASE64URL.matcher(part).matches() || !canonical(part)) {
                throw new TokenRefusedException("A part of the token is not unpadded base64url");
            }
        }
    }

    // Writing the bytes again must give the same text: no unused bit of the last character is set.
    private static boolean canonical(String part) {
        try {
            var bytes = Base64.getUrlDecoder().decode(part);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(part);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private InternalClaims read(String token) throws ParseException, GeneralSecurityException, TokenRefusedException {
        // Refuses "alg: none" and an encrypted token.
        var jwt = SignedJWT.parse(token);
        // The algorithm is fixed here. The header does not choose it, and it chooses no key.
        if (!JWSAlgorithm.EdDSA.equals(jwt.getHeader().getAlgorithm())) {
            throw new TokenRefusedException("The algorithm is not EdDSA");
        }
        if (jwt.getHeader().getCriticalParams() != null) {
            throw new TokenRefusedException("The header names an extension that is not understood");
        }
        var claims = jwt.getJWTClaimsSet();
        // The issuer says which key to try. Nothing else it says counts before the signature has passed.
        var issuer = claims.getIssuer();
        var key = issuer == null ? null : issuerKeys.get(issuer);
        if (key == null) {
            throw new TokenRefusedException("The issuer is not known");
        }
        var signature = Signature.getInstance("Ed25519");
        signature.initVerify(key);
        signature.update(jwt.getSigningInput());
        if (!signature.verify(jwt.getSignature().decode())) {
            throw new TokenRefusedException("The signature is wrong");
        }
        return check(issuer, claims, jwt.getPayload().toJSONObject());
    }

    private InternalClaims check(String issuer, JWTClaimsSet claims, Map<String, Object> written)
            throws ParseException, TokenRefusedException {
        if (!claims.getAudience().equals(List.of(audience))) {
            throw new TokenRefusedException("The audience is not " + audience);
        }
        var issued = time(written, "iat").orElseThrow(() -> new TokenRefusedException("The issue time is missing"));
        var expires = time(written, "exp").orElseThrow(() -> new TokenRefusedException("The expiry is missing"));
        var lifetime = Duration.between(issued, expires);
        if (!lifetime.isPositive() || lifetime.compareTo(MAX_LIFETIME) > 0) {
            throw new TokenRefusedException("The lifetime is not above zero and at most " + MAX_LIFETIME);
        }
        Instant now = clock.instant();
        if (!now.isBefore(expires.plus(LEEWAY))) {
            throw new TokenRefusedException("The token has expired");
        }
        var latestStart = now.plus(LEEWAY);
        var notBefore = time(written, "nbf");
        if (issued.isAfter(latestStart)
                || notBefore.isPresent() && notBefore.get().isAfter(latestStart)) {
            throw new TokenRefusedException("The token is not valid yet");
        }
        var subject = claims.getStringClaim("sub");
        if (subject == null || subject.isBlank()) {
            throw new TokenRefusedException("The subject is missing");
        }
        var role = claims.getStringClaim("role");
        if (role == null || !ROLE.matcher(role).matches()) {
            throw new TokenRefusedException("The role is missing or malformed");
        }
        return new InternalClaims(issuer, subject, role, scope(claims));
    }

    // Whole seconds since 1970, as the callers write them. Read as written: the parser's own dates round a fraction
    // away and let a huge number wrap round.
    private static Optional<Instant> time(Map<String, Object> written, String name) throws TokenRefusedException {
        if (!written.containsKey(name)) {
            return Optional.empty();
        }
        if (written.get(name) instanceof Long seconds && seconds >= 0 && seconds <= LAST_SECOND) {
            return Optional.of(Instant.ofEpochSecond(seconds));
        }
        throw new TokenRefusedException("The claim " + name + " is not a time in whole seconds");
    }

    // Exactly one of the two: a marketplace id, or the scope "platform".
    private static Optional<UUID> scope(JWTClaimsSet claims) throws ParseException, TokenRefusedException {
        boolean scoped = claims.getClaims().containsKey("scope");
        boolean ofMarketplace = claims.getClaims().containsKey("marketplace_id");
        if (scoped == ofMarketplace) {
            throw new TokenRefusedException("A token has a marketplace id or a scope, one of the two");
        }
        if (scoped) {
            if (!"platform".equals(claims.getStringClaim("scope"))) {
                throw new TokenRefusedException("The only scope is platform");
            }
            return Optional.empty();
        }
        var id = claims.getStringClaim("marketplace_id");
        if (id == null) {
            throw new TokenRefusedException("The marketplace id is empty");
        }
        if (!UUID_FORM.matcher(id).matches()) {
            throw new TokenRefusedException("The marketplace id is not a UUID");
        }
        return Optional.of(UUID.fromString(id));
    }
}
