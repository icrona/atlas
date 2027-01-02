package dev.atlas.payments.integration;

import com.nimbusds.jose.util.Base64URL;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Mints internal tokens for tests. {@code edge-api} signs with the development key of {@code infra/compose/dev.env}.
 *
 * <pre>{@code
 * stub.withInterceptors(TestTokens.bearer(TestTokens.from("edge-api").marketplace(shop).sign()));
 * }</pre>
 */
final class TestTokens {

    static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static final Map<String, String> DEV = devEnv();

    private TestTokens() {}

    static PrivateKey keyOf(String issuer) {
        return switch (issuer) {
            case "edge-api" -> privateKey(DEV.get("EDGE_API_TOKEN_PRIVATE_KEY"));
            case "payments" -> privateKey(DEV.get("PAYMENTS_DEV_TOKEN_PRIVATE_KEY"));
            default -> throw new IllegalArgumentException("No test key for " + issuer);
        };
    }

    /** A token of the issuer with audience payments and platform scope. */
    static Builder from(String issuer) {
        return new Builder(issuer);
    }

    static ClientInterceptor bearer(String token) {
        return new ClientInterceptor() {
            @Override
            public <Q, R> ClientCall<Q, R> interceptCall(
                    MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
                return new SimpleForwardingClientCall<>(next.newCall(method, options)) {
                    @Override
                    public void start(Listener<R> listener, Metadata headers) {
                        headers.put(AUTHORIZATION, "Bearer " + token);
                        super.start(listener, headers);
                    }
                };
            }
        };
    }

    static final class Builder {

        private final Map<String, Object> claims = new LinkedHashMap<>();
        private PrivateKey key;
        private String algorithm = "EdDSA";

        private Builder(String issuer) {
            var now = Instant.now().getEpochSecond();
            claims.put("iss", issuer);
            claims.put("aud", "payments");
            claims.put("sub", "test");
            claims.put("role", "ops_admin");
            claims.put("scope", "platform");
            claims.put("iat", now);
            claims.put("exp", now + 60);
        }

        Builder claim(String name, Object value) {
            claims.put(name, value);
            return this;
        }

        Builder without(String name) {
            claims.remove(name);
            return this;
        }

        Builder marketplace(UUID id) {
            return without("scope").claim("marketplace_id", id.toString());
        }

        Builder times(Instant issued, Instant expires) {
            return claim("iat", issued.getEpochSecond()).claim("exp", expires.getEpochSecond());
        }

        /** Signs with another key than the issuer's own. */
        Builder signedWith(PrivateKey other) {
            key = other;
            return this;
        }

        /** Names another algorithm in the header. */
        Builder algorithm(String name) {
            algorithm = name;
            return this;
        }

        String sign() {
            var input = part(Map.of("alg", algorithm, "typ", "JWT")) + "." + part(claims);
            try {
                var signature = Signature.getInstance("Ed25519");
                signature.initSign(key != null ? key : keyOf((String) claims.get("iss")));
                signature.update(input.getBytes(StandardCharsets.US_ASCII));
                return input + "." + Base64URL.encode(signature.sign());
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        /** The token with no signature at all, as {@code alg: none} is written. */
        String unsigned() {
            return part(Map.of("alg", "none")) + "." + part(claims) + ".";
        }

        private static String part(Map<String, ?> json) {
            var text = json.entrySet().stream()
                    .map(e -> "\"" + e.getKey() + "\":" + literal(e.getValue()))
                    .collect(Collectors.joining(",", "{", "}"));
            return Base64URL.encode(text).toString();
        }

        // The values of these tests need no escaping.
        private static String literal(Object value) {
            if (value instanceof java.util.List<?> list) {
                return list.stream().map(Builder::literal).collect(Collectors.joining(",", "[", "]"));
            }
            return value instanceof String text ? "\"" + text + "\"" : String.valueOf(value);
        }
    }

    static KeyPair newKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String devValue(String name) {
        return DEV.get(name);
    }

    private static PrivateKey privateKey(String base64) {
        try {
            return KeyFactory.getInstance("Ed25519")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> devEnv() {
        try {
            return Files.readAllLines(Path.of(System.getProperty("atlas.dev.env"))).stream()
                    .filter(line -> !line.startsWith("#") && line.contains("="))
                    .map(line -> line.split("=", 2))
                    .collect(Collectors.toUnmodifiableMap(pair -> pair[0], pair -> pair[1]));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
