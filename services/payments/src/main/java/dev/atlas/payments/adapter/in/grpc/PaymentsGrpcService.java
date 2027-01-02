package dev.atlas.payments.adapter.in.grpc;

import com.google.rpc.BadRequest;
import dev.atlas.contracts.payments.v1.PaymentsServiceGrpc;
import dev.atlas.contracts.payments.v1.RegisterMarketplaceRequest;
import dev.atlas.contracts.payments.v1.RegisterMarketplaceResponse;
import dev.atlas.contracts.payments.v1.RegisterSellerRequest;
import dev.atlas.contracts.payments.v1.RegisterSellerResponse;
import dev.atlas.payments.application.RegisterMarketplace;
import dev.atlas.payments.application.RegisterSeller;
import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.FeeRule;
import dev.atlas.payments.domain.MarketplaceId;
import dev.atlas.payments.domain.SellerId;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.api.trace.Span;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.MDC;

/** The methods built so far. The others of the contract answer {@code UNIMPLEMENTED}. */
public final class PaymentsGrpcService extends PaymentsServiceGrpc.PaymentsServiceImplBase {

    private final RegisterMarketplace registerMarketplace;
    private final RegisterSeller registerSeller;

    public PaymentsGrpcService(RegisterMarketplace registerMarketplace, RegisterSeller registerSeller) {
        this.registerMarketplace = registerMarketplace;
        this.registerSeller = registerSeller;
    }

    /** Who is calling, as {@link TokenInterceptor} found it. Without the interceptor no method runs. */
    private static Caller caller() {
        return Objects.requireNonNull(TokenInterceptor.CALLER.get(), "No token check ran before this call");
    }

    @Override
    public void registerMarketplace(
            RegisterMarketplaceRequest request, StreamObserver<RegisterMarketplaceResponse> response) {
        var violations = new ArrayList<BadRequest.FieldViolation>();
        var marketplaceId = read(violations, "marketplace_id", () -> MarketplaceId.parse(request.getMarketplaceId()));
        var feeRule = feeRule(violations, request);
        answer("RegisterMarketplace", response, violations, marketplaceId, () -> {
            registerMarketplace.register(caller(), marketplaceId.orElseThrow(), feeRule.orElseThrow());
            return RegisterMarketplaceResponse.getDefaultInstance();
        });
    }

    @Override
    public void registerSeller(RegisterSellerRequest request, StreamObserver<RegisterSellerResponse> response) {
        var violations = new ArrayList<BadRequest.FieldViolation>();
        var sellerId = read(violations, "seller_id", () -> SellerId.parse(request.getSellerId()));
        var marketplaceId = caller().marketplaceId();
        sellerId.ifPresent(id -> Span.current().setAttribute("atlas.seller_id", id.toString()));
        answer("RegisterSeller", response, violations, marketplaceId, () -> {
            registerSeller.register(caller(), sellerId.orElseThrow());
            return RegisterSellerResponse.getDefaultInstance();
        });
    }

    // One problem for each field, so that the caller hears all of them at once.
    private static Optional<FeeRule> feeRule(
            List<BadRequest.FieldViolation> violations, RegisterMarketplaceRequest request) {
        if (!request.hasFeeRule()) {
            violations.add(violation("fee_rule", "A fee rule is required"));
            return Optional.empty();
        }
        var rate = request.getFeeRule().getRateBps();
        var fixed = request.getFeeRule().getFixedMinor();
        if (!FeeRule.isRate(rate)) {
            violations.add(
                    violation("fee_rule.rate_bps", "A rate is from 0 to " + FeeRule.MAX_RATE_BPS + " basis points"));
        }
        if (!FeeRule.isFixedAmount(fixed)) {
            violations.add(violation("fee_rule.fixed_minor", "A fixed amount is not below zero"));
        }
        return FeeRule.isRate(rate) && FeeRule.isFixedAmount(fixed)
                ? Optional.of(new FeeRule(rate, fixed))
                : Optional.empty();
    }

    private static <T> Optional<T> read(List<BadRequest.FieldViolation> violations, String field, Supplier<T> value) {
        try {
            return Optional.of(value.get());
        } catch (IllegalArgumentException e) {
            violations.add(violation(field, e.getMessage()));
            return Optional.empty();
        }
    }

    private static BadRequest.FieldViolation violation(String field, String text) {
        return BadRequest.FieldViolation.newBuilder()
                .setField(field)
                .setDescription(text)
                .build();
    }

    // The marketplace goes on every log line and on the span, where it is known.
    private static <R> void answer(
            String method,
            StreamObserver<R> response,
            List<BadRequest.FieldViolation> violations,
            Optional<MarketplaceId> marketplaceId,
            Supplier<R> act) {
        // Work whose caller has given up is not started (architecture, section 7.3).
        var deadline = Context.current().getDeadline();
        if (deadline != null && deadline.isExpired()) {
            response.onError(Status.DEADLINE_EXCEEDED
                    .withDescription("The deadline passed before the work began")
                    .asRuntimeException());
            return;
        }
        if (!violations.isEmpty()) {
            response.onError(GrpcFailures.invalid(violations));
            return;
        }
        R result;
        var id = marketplaceId.map(MarketplaceId::toString).orElse(null);
        if (id != null) {
            Span.current().setAttribute("atlas.marketplace_id", id);
        }
        try (var logged = MDC.putCloseable("marketplace_id", id)) {
            try {
                result = act.get();
            } catch (RuntimeException e) {
                response.onError(GrpcFailures.of(method, e));
                return;
            }
        }
        response.onNext(result);
        response.onCompleted();
    }
}
