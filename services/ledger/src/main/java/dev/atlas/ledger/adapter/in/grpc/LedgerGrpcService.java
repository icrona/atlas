package dev.atlas.ledger.adapter.in.grpc;

import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.contracts.ledger.v1.GetBalanceResponse;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.contracts.ledger.v1.OpenAccountResponse;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import dev.atlas.contracts.ledger.v1.Refusal;
import dev.atlas.contracts.ledger.v1.RefusalReason;
import dev.atlas.ledger.adapter.contract.EntryMessages;
import dev.atlas.ledger.application.GetBalance;
import dev.atlas.ledger.application.OpenAccount;
import dev.atlas.ledger.application.PostEntry;
import dev.atlas.ledger.application.PostResult;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.MarketplaceId;
import io.grpc.stub.StreamObserver;
import java.util.Currency;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

public final class LedgerGrpcService extends LedgerServiceGrpc.LedgerServiceImplBase {

    private final GetBalance getBalance;
    private final OpenAccount openAccount;

    private final PostEntry postEntry;

    public LedgerGrpcService(GetBalance getBalance, OpenAccount openAccount, PostEntry postEntry) {
        this.postEntry = postEntry;
        this.getBalance = getBalance;
        this.openAccount = openAccount;
    }

    /**
     * Who is calling. There is no token check yet, so every call is treated as {@code payments} with platform scope.
     * The token check supplies the caller here, and nowhere else.
     */
    private static Caller caller() {
        return Caller.platform(Caller.PAYMENTS);
    }

    @Override
    public void getBalance(GetBalanceRequest request, StreamObserver<GetBalanceResponse> response) {
        answer(
                "GetBalance",
                response,
                () -> AccountId.parse(request.getAccountId()),
                id -> toResponse(getBalance.getBalance(id)));
    }

    @Override
    public void openAccount(OpenAccountRequest request, StreamObserver<OpenAccountResponse> response) {
        record Command(IdempotencyKey key, AccountOpening opening) {}
        answer(
                "OpenAccount",
                response,
                () -> new Command(
                        new IdempotencyKey(request.getIdempotencyKey()),
                        new AccountOpening(
                                marketplace(request.getMarketplaceId()),
                                AccountType.valueOf(request.getType()),
                                request.getOwnerRef(),
                                Currency.getInstance(request.getCurrency()))),
                command -> OpenAccountResponse.newBuilder()
                        .setAccountId(openAccount
                                .open(caller(), command.key(), command.opening())
                                .toString())
                        .build());
    }

    @Override
    public void postEntry(PostEntryRequest request, StreamObserver<PostEntryResponse> response) {
        answer(
                "PostEntry",
                response,
                () -> PostRequests.toEntry(request),
                entry -> toResponse(postEntry.post(caller(), entry)));
    }

    private static PostEntryResponse toResponse(PostResult result) {
        var response = PostEntryResponse.newBuilder();
        switch (result) {
            case PostResult.Accepted accepted -> response.setEntry(EntryMessages.entry(accepted.entry()));
            case PostResult.Refused refused ->
                response.setRefusal(Refusal.newBuilder()
                        .setReason(
                                switch (refused.reason()) {
                                    case INSUFFICIENT_FUNDS -> RefusalReason.REFUSAL_REASON_INSUFFICIENT_FUNDS;
                                }));
        }
        return response.build();
    }

    // Two steps, so that only what is wrong with the request is blamed on the caller: an IllegalArgumentException
    // from the second step is a defect.
    private static <C, R> void answer(String method, StreamObserver<R> response, Supplier<C> read, Function<C, R> act) {
        C command;
        try {
            command = read.get();
        } catch (IllegalArgumentException e) {
            response.onError(GrpcFailures.invalid(e.getMessage()));
            return;
        }
        R result;
        try {
            result = act.apply(command);
        } catch (RuntimeException e) {
            response.onError(GrpcFailures.of(method, e));
            return;
        }
        response.onNext(result);
        response.onCompleted();
    }

    private static Optional<MarketplaceId> marketplace(String id) {
        return id.isEmpty() ? Optional.empty() : Optional.of(MarketplaceId.parse(id));
    }

    private static GetBalanceResponse toResponse(Account account) {
        return GetBalanceResponse.newBuilder()
                .setAccountId(account.id().toString())
                .setType(account.type().name())
                .setBalance(dev.atlas.contracts.ledger.v1.Money.newBuilder()
                        .setAmountMinor(account.balance().amountMinor())
                        .setCurrency(account.balance().currency().getCurrencyCode()))
                .build();
    }
}
