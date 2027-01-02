package dev.atlas.payments.adapter.out.ledger;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.ErrorInfo;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.libs.token.InternalTokenSigner;
import dev.atlas.libs.trace.TraceContexts;
import dev.atlas.payments.application.LedgerException;
import dev.atlas.payments.application.LedgerException.Outcome;
import dev.atlas.payments.application.port.out.Ledger;
import dev.atlas.payments.domain.AccountId;
import dev.atlas.payments.domain.AccountOpening;
import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.MarketplaceId;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The client of the ledger. It balances round robin over the addresses of the name and makes one attempt for each call:
 * only {@code edge-api}, the first caller, retries (architecture, section 7.3). Each call carries the current trace,
 * with or without the Java agent.
 */
public final class GrpcLedger implements Ledger, AutoCloseable {

    private static final String AUDIENCE = "ledger";
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    // gRPC doubles its wait between failed connections up to two minutes. The rule is 2 seconds at most.
    private static final Duration LONGEST_RECONNECT_WAIT = Duration.ofSeconds(2);

    private static final AttributeKey<String> METHOD = AttributeKey.stringKey("method");
    private static final AttributeKey<String> STATUS = AttributeKey.stringKey("status");

    private final InternalTokenSigner signer;
    private final LongCounter answers;
    private final Duration deadline;
    private final ManagedChannel channel;
    private final ScheduledExecutorService reconnect = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ledger-reconnect").factory());

    /**
     * {@code address} is {@code host:port}. {@code deadline} bounds a call whose caller set none, or a later one.
     */
    public GrpcLedger(String address, InternalTokenSigner signer, Duration deadline, Meter meter) {
        this.signer = signer;
        this.answers = meter.counterBuilder("atlas_ledger_answers")
                .setDescription("Calls to the ledger, by method and the status they ended with")
                .build();
        this.deadline = deadline;
        this.channel = ManagedChannelBuilder.forTarget("dns:///" + address)
                // The services speak plain text inside the network (mutual TLS is milestone 6).
                .usePlaintext()
                .defaultLoadBalancingPolicy("round_robin")
                .disableRetry()
                // A policy published in DNS must not add a retry.
                .disableServiceConfigLookUp()
                .build();
        var period = LONGEST_RECONNECT_WAIT.toMillis();
        // Only cuts a wait short: a channel that is not waiting is left as it is.
        reconnect.scheduleWithFixedDelay(channel::resetConnectBackoff, period, period, TimeUnit.MILLISECONDS);
    }

    @Override
    public AccountId openAccount(Caller actingFor, AccountOpening opening) {
        var request = OpenAccountRequest.newBuilder()
                .setIdempotencyKey(opening.idempotencyKey())
                .setMarketplaceId(opening.marketplaceId().toString())
                .setType(opening.type().name())
                .setOwnerRef(opening.ownerRef())
                .setCurrency(AccountOpening.CURRENCY.getCurrencyCode())
                .build();
        try {
            // The caller's own deadline travels with the call too, and the earlier of the two holds.
            var response = LedgerServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers(actingFor)))
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS)
                    .openAccount(request);
            answered("OpenAccount", Status.Code.OK);
            return AccountId.parse(response.getAccountId());
        } catch (StatusRuntimeException e) {
            answered("OpenAccount", e.getStatus().getCode());
            throw failure("The ledger did not open the account: ", e);
        }
    }

    // One token for one call. The agent, when attached, replaces the trace header with that of its own span.
    private Metadata headers(Caller actingFor) {
        var headers = new Metadata();
        headers.put(
                AUTHORIZATION,
                "Bearer "
                        + signer.sign(
                                AUDIENCE,
                                actingFor.subject(),
                                actingFor.role(),
                                actingFor.marketplaceId().map(MarketplaceId::value)));
        W3CTraceContextPropagator.getInstance().inject(Context.current(), headers, (carrier, name, value) -> {
            if (TraceContexts.TRACEPARENT.equals(name)) {
                carrier.put(Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER), value);
            }
        });
        return headers;
    }

    private void answered(String method, Status.Code status) {
        answers.add(1, Attributes.of(METHOD, method, STATUS, status.name()));
    }

    private static LedgerException failure(String what, StatusRuntimeException e) {
        var status = e.getStatus().getCode();
        var outcome = switch (status) {
            case ABORTED -> Outcome.BUSY;
            case RESOURCE_EXHAUSTED -> Outcome.OVERLOADED;
            // A broken connection is UNAVAILABLE.
            case UNAVAILABLE, DEADLINE_EXCEEDED, INTERNAL, UNKNOWN, CANCELLED -> Outcome.UNKNOWN;
            case ALREADY_EXISTS -> Outcome.KEY_USED_DIFFERENTLY;
            default -> Outcome.DEFECT;
        };
        return new LedgerException(outcome, code(e), status == Status.Code.DEADLINE_EXCEEDED, what + e.getStatus(), e);
    }

    // The ledger's detail code travels in an ErrorInfo.
    private static String code(StatusRuntimeException failure) {
        var status = StatusProto.fromThrowable(failure);
        if (status == null) {
            return null;
        }
        for (var detail : status.getDetailsList()) {
            if (detail.is(ErrorInfo.class)) {
                try {
                    return detail.unpack(ErrorInfo.class).getReason();
                } catch (InvalidProtocolBufferException e) {
                    return null;
                }
            }
        }
        return null;
    }

    @Override
    public void close() {
        reconnect.shutdownNow();
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            channel.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
