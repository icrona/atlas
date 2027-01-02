package dev.atlas.payments.adapter.out.ledger;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.libs.token.InternalTokenSigner;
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
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The client of the ledger. It balances round robin over the addresses of the name and makes one attempt for each call:
 * only {@code edge-api}, the first caller, retries (architecture, section 7.3). The Java agent carries the trace on each
 * call.
 */
public final class GrpcLedger implements Ledger, AutoCloseable {

    private static final String AUDIENCE = "ledger";
    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    // gRPC doubles its wait between failed connections up to two minutes. The rule is 2 seconds at most.
    private static final Duration LONGEST_RECONNECT_WAIT = Duration.ofSeconds(2);

    private final InternalTokenSigner signer;
    private final Duration deadline;
    private final ManagedChannel channel;
    private final ScheduledExecutorService reconnect = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ledger-reconnect").factory());

    /**
     * {@code address} is {@code host:port}. {@code deadline} bounds a call whose caller set none, or a later one.
     */
    public GrpcLedger(String address, InternalTokenSigner signer, Duration deadline) {
        this.signer = signer;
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
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(token(actingFor)))
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS)
                    .openAccount(request);
            return AccountId.parse(response.getAccountId());
        } catch (StatusRuntimeException e) {
            throw new LedgerException(outcome(e), "The ledger did not open the account: " + e.getStatus(), e);
        }
    }

    // One token for one call.
    private Metadata token(Caller actingFor) {
        var headers = new Metadata();
        headers.put(
                AUTHORIZATION,
                "Bearer "
                        + signer.sign(
                                AUDIENCE,
                                actingFor.subject(),
                                actingFor.role(),
                                actingFor.marketplaceId().map(MarketplaceId::value)));
        return headers;
    }

    private static Outcome outcome(StatusRuntimeException failure) {
        return switch (failure.getStatus().getCode()) {
            case UNAVAILABLE, ABORTED, CANCELLED -> Outcome.NO_ANSWER;
            case DEADLINE_EXCEEDED -> Outcome.DEADLINE_PASSED;
            case RESOURCE_EXHAUSTED -> Outcome.OVERLOADED;
            case ALREADY_EXISTS -> Outcome.KEY_USED_DIFFERENTLY;
            default -> Outcome.DEFECT;
        };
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
