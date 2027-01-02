package dev.atlas.ledger.adapter.in.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.rpc.ErrorInfo;
import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.application.UnknownAccountException;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Hostile input over a real gRPC server with the real interceptor. The one use case behind it knows no account, so
 * {@code NOT_FOUND} means that a call got through.
 */
class TokenInterceptorTest {

    private static final long NOW = 1_800_000_000;
    private static final String HEADER = "{\"alg\":\"EdDSA\"}";
    private static final String IDENTITY =
            "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"ops_admin\"";
    private static final String TIMES = "\"iat\":" + NOW + ",\"exp\":" + (NOW + 60);
    private static final String CLAIMS =
            "{" + IDENTITY.replace("payments", "edge-api") + ",\"scope\":\"platform\"," + TIMES + "}";
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private static KeyPair pair;
    private static Server server;
    private static ManagedChannel channel;

    @BeforeAll
    static void start() throws GeneralSecurityException, IOException {
        pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var verifier = new TokenVerifier(
                Map.of("edge-api", pair.getPublic()), Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
        var service = new LedgerGrpcService(
                (caller, id) -> {
                    throw new UnknownAccountException(id);
                },
                null,
                null,
                null,
                null,
                null);
        server = ServerBuilder.forPort(0)
                .addService(ServerInterceptors.intercept(service, new TokenInterceptor(verifier)))
                .build()
                .start();
        channel = ManagedChannelBuilder.forAddress("localhost", server.getPort())
                .usePlaintext()
                .build();
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void aGoodTokenGetsThrough() {
        assertThat(call("Bearer " + sign(HEADER, CLAIMS)).getCode()).isEqualTo(Status.Code.NOT_FOUND);
    }

    // The header is the JSON value null: the parser fails with a NullPointerException.
    @Test
    void aHeaderThatIsJsonNullIsAnInvalidToken() {
        assertRefused("Bearer bnVsbA.e30.AAAA");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "7", "{", "{\"alg\":7}", "{\"alg\":\"eddsa\"}", "{\"alg\":\"EDDSA\"}"})
    void aHeaderThatIsNotTheExpectedOneIsRefused(String header) {
        assertRefused("Bearer " + sign(header, CLAIMS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "7", "\"text\""})
    void claimsThatAreNotAnObjectAreRefused(String claims) {
        assertRefused("Bearer " + sign(HEADER, claims));
    }

    @Test
    void aMemberThatIsThereTwiceIsRefused() {
        assertRefused("Bearer " + sign("{\"alg\":\"EdDSA\",\"alg\":\"EdDSA\"}", CLAIMS));
        assertRefused("Bearer " + sign(HEADER, CLAIMS.replace("\"sub\":\"s\"", "\"sub\":\"s\",\"sub\":\"t\"")));
        assertRefused("Bearer " + sign(HEADER, CLAIMS.replace("\"scope\"", "\"exp\":" + NOW + ",\"scope\"")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"iat\":1800000000.5,\"exp\":1800000060",
                "\"iat\":1800000000,\"exp\":1800000059.9",
                "\"iat\":1800000000,\"exp\":1e300",
                "\"iat\":1800000000,\"exp\":99999999999999999999",
                "\"iat\":1800000000,\"exp\":9223372036854775807",
                "\"iat\":-9223372036854775808,\"exp\":1800000060",
                "\"iat\":1800000000,\"exp\":1800000060,\"nbf\":1e300"
            })
    void aTimeThatIsNotAWholeNumberOfSecondsInRangeIsRefused(String times) {
        assertRefused("Bearer " + sign(HEADER, CLAIMS.replace(TIMES, times)));
    }

    @Test
    void aTruncatedSignatureIsRefused() {
        var token = sign(HEADER, CLAIMS);

        // 86 characters hold 64 bytes. Both of these are still well-formed base64url.
        assertRefused("Bearer " + token.substring(0, token.length() - 2));
        assertRefused("Bearer " + token.substring(0, token.length() - 22));
    }

    // S + L signs the same input as S in a verifier that does not check the range (RFC 8032, section 5.1.7).
    @Test
    void aMalleableSignatureIsRefused() {
        var parts = sign(HEADER, CLAIMS).split("\\.");
        var signature = Base64.getUrlDecoder().decode(parts[2]);
        var order = BigInteger.TWO.pow(252).add(new BigInteger("27742317777372353535851937790883648493"));
        var s = new BigInteger(1, reversed(Arrays.copyOfRange(signature, 32, 64)));
        var big = reversed(s.add(order).toByteArray());
        System.arraycopy(Arrays.copyOf(big, 32), 0, signature, 32, 32);

        assertRefused("Bearer " + parts[0] + "." + parts[1] + "." + encode(signature));
    }

    @Test
    void onlyThreeCanonicalUnpaddedPartsAreRead() {
        var token = sign(HEADER, CLAIMS);
        var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        // The last character of a signature carries two bits. The next letter decodes to the same bytes.
        var last = alphabet.charAt(alphabet.indexOf(token.charAt(token.length() - 1)) + 1);
        var parts = token.split("\\.");

        for (var other : List.of(
                token.substring(0, token.length() - 1) + last,
                token + "==",
                parts[0] + "=." + parts[1] + "." + parts[2],
                token + "*",
                parts[0] + "." + parts[1] + " ." + parts[2],
                " " + token,
                token + " ",
                token + ".",
                token + ".AAAA",
                parts[0] + "." + parts[1],
                parts[0] + "." + parts[1] + ".")) {
            assertRefused("Bearer " + other);
        }
    }

    @Test
    void oneBearerEntryAndNoOtherSchemeIsAccepted() {
        var token = "Bearer " + sign(HEADER, CLAIMS);

        assertRefused();
        assertRefused(token, token);
        assertRefused(token, "Basic dXNlcjpwYXNz");
        assertRefused("Basic dXNlcjpwYXNz");
        assertRefused(sign(HEADER, CLAIMS));
        assertRefused("bearer " + sign(HEADER, CLAIMS));
    }

    private static void assertRefused(String... authorization) {
        var status = call(authorization);

        assertThat(status.getCode()).as(Arrays.toString(authorization)).isEqualTo(Status.Code.UNAUTHENTICATED);
        assertThat(status.getDescription()).isEqualTo("The token is not accepted");
    }

    private static Status call(String... authorization) {
        var headers = new Metadata();
        for (var value : authorization) {
            headers.put(AUTHORIZATION, value);
        }
        var stub = LedgerServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        try {
            stub.getBalance(GetBalanceRequest.newBuilder()
                    .setAccountId("00000000-0000-7000-8000-000000000001")
                    .build());
            return Status.OK;
        } catch (StatusRuntimeException e) {
            var details = StatusProto.fromThrowable(e);
            if (e.getStatus().getCode() == Status.Code.UNAUTHENTICATED) {
                assertThat(details.getDetails(0).is(ErrorInfo.class)).isTrue();
            }
            return e.getStatus();
        }
    }

    private static byte[] reversed(byte[] bytes) {
        var reversed = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            reversed[i] = bytes[bytes.length - 1 - i];
        }
        return reversed;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sign(String header, String claims) {
        var input =
                encode(header.getBytes(StandardCharsets.UTF_8)) + "." + encode(claims.getBytes(StandardCharsets.UTF_8));
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(pair.getPrivate());
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encode(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
