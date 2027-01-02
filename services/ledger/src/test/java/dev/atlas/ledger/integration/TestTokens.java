package dev.atlas.ledger.integration;

import com.nimbusds.jose.util.Base64URL;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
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
 * Mints internal tokens for tests. {@code edge-api} and {@code payments} sign with the development keys of
 * {@code infra/compose/dev.env}. {@code recon} has no key there yet, so each test run makes its own.
 *
 * <pre>{@code
 * stub.withInterceptors(TestTokens.asTheRightCaller());   // a valid token on every call
 * TestTokens.from("payments").marketplace(shop).sign();   // one token, to send or to spoil
 * }</pre>
 */
final class TestTokens {

    static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static final Map<String, String> DEV = devEnv();
    private static final KeyPair RECON = newKeyPair();

    private TestTokens() {}

    /** The settings that make a ledger trust these keys. */
    static String[] ledgerSettings() {
        return new String[] {
            "--ATLAS_PROFILE=ci",
            "--LEDGER_EDGE_API_PUBLIC_KEY=" + DEV.get("LEDGER_EDGE_API_PUBLIC_KEY"),
            "--LEDGER_PAYMENTS_DEV_PUBLIC_KEY=" + DEV.get("LEDGER_PAYMENTS_DEV_PUBLIC_KEY"),
            "--LEDGER_RECON_PUBLIC_KEY="
                    + Base64.getEncoder().encodeToString(RECON.getPublic().getEncoded())
        };
    }

    static PrivateKey keyOf(String issuer) {
        return switch (issuer) {
            case "edge-api" -> privateKey(DEV.get("EDGE_API_TOKEN_PRIVATE_KEY"));
            case "payments" -> privateKey(DEV.get("PAYMENTS_DEV_TOKEN_PRIVATE_KEY"));
            case "recon" -> RECON.getPrivate();
            default -> throw new IllegalArgumentException("No test key for " + issuer);
        };
    }

    /** A token of the issuer that the ledger accepts, with platform scope. */
    static Builder from(String issuer) {
        return new Builder(issuer);
    }

    static ClientInterceptor bearer(String token) {
        return attach(method -> token);
    }

    /** A fresh token on each call: {@code payments} for the commands, {@code edge-api} for the queries. */
    static ClientInterceptor asTheRightCaller() {
        var commands = java.util.Set.of(
                LedgerServiceGrpc.getPostEntryMethod().getFullMethodName(),
                LedgerServiceGrpc.getOpenAccountMethod().getFullMethodName());
        return attach(method ->
                from(commands.contains(method) ? "payments" : "edge-api").sign());
    }

    private static ClientInterceptor attach(java.util.function.UnaryOperator<String> token) {
        return new ClientInterceptor() {
            @Override
            public <Q, R> ClientCall<Q, R> interceptCall(
                    MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
                return new SimpleForwardingClientCall<>(next.newCall(method, options)) {
                    @Override
                    public void start(Listener<R> listener, Metadata headers) {
                        headers.put(AUTHORIZATION, "Bearer " + token.apply(method.getFullMethodName()));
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
            claims.put("aud", "ledger");
            claims.put("sub", "test");
            claims.put(
                    "role",
                    switch (issuer) {
                        case "edge-api" -> "ops_admin";
                        case "recon" -> "service";
                        default -> "marketplace_api";
                    });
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
