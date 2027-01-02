package dev.atlas.payments.adapter.in.grpc;

import dev.atlas.payments.domain.Caller;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks the internal token and the allow-list before a method runs, so a refused call does no work and never reaches
 * the database. The method gets a {@link Caller} and never sees the token. Health checks need none.
 */
public final class TokenInterceptor implements ServerInterceptor {

    static final Context.Key<Caller> CALLER = Context.key("atlas-caller");

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final String BEARER = "Bearer ";
    private static final String HEALTH_SERVICE = "grpc.health.v1.Health";
    private static final Logger log = LoggerFactory.getLogger(TokenInterceptor.class);

    private final TokenVerifier verifier;

    public TokenInterceptor(TokenVerifier verifier) {
        this.verifier = verifier;
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(
            ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next) {
        var method = call.getMethodDescriptor();
        if (HEALTH_SERVICE.equals(method.getServiceName())) {
            return next.startCall(call, headers);
        }
        TokenIdentity token;
        try {
            token = verifier.verify(bearer(headers));
        } catch (InvalidTokenException e) {
            log.info("{} refused: {}", method.getBareMethodName(), e.getMessage());
            // The caller is told no more than that: the reason is in the log.
            return refuse(
                    call,
                    GrpcFailures.withCode(Status.Code.UNAUTHENTICATED, "INVALID_TOKEN", "The token is not accepted"));
        }
        var caller = AllowList.admit(method.getFullMethodName(), token);
        if (caller.isEmpty()) {
            log.warn(
                    "{} refused: not allowed for {} with role {}",
                    method.getBareMethodName(),
                    token.issuer(),
                    token.role());
            return refuse(
                    call,
                    GrpcFailures.withCode(
                            Status.Code.PERMISSION_DENIED, "FORBIDDEN", "The caller may not use this method"));
        }
        return Contexts.interceptCall(Context.current().withValue(CALLER, caller.get()), call, headers, next);
    }

    private static String bearer(Metadata headers) throws InvalidTokenException {
        var values = new ArrayList<String>();
        var all = headers.getAll(AUTHORIZATION);
        if (all != null) {
            all.forEach(values::add);
        }
        if (values.size() != 1 || !values.getFirst().startsWith(BEARER)) {
            throw new InvalidTokenException("There is no single bearer token");
        }
        return values.getFirst().substring(BEARER.length());
    }

    private static <Q, R> ServerCall.Listener<Q> refuse(ServerCall<Q, R> call, StatusRuntimeException failure) {
        var trailers = failure.getTrailers();
        call.close(failure.getStatus(), trailers == null ? new Metadata() : trailers);
        return new ServerCall.Listener<>() {};
    }
}
