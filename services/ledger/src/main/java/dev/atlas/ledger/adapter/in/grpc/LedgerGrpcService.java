package dev.atlas.ledger.adapter.in.grpc;

import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.contracts.ledger.v1.GetBalanceResponse;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.contracts.ledger.v1.ListAccountsRequest;
import dev.atlas.contracts.ledger.v1.ListAccountsResponse;
import dev.atlas.contracts.ledger.v1.ListEntriesRequest;
import dev.atlas.contracts.ledger.v1.ListEntriesResponse;
import dev.atlas.contracts.ledger.v1.OpenAccountRequest;
import dev.atlas.contracts.ledger.v1.OpenAccountResponse;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import dev.atlas.contracts.ledger.v1.Refusal;
import dev.atlas.contracts.ledger.v1.RefusalReason;
import dev.atlas.contracts.ledger.v1.TrialBalanceRequest;
import dev.atlas.contracts.ledger.v1.TrialBalanceResponse;
import dev.atlas.ledger.adapter.contract.EntryMessages;
import dev.atlas.ledger.application.AccountPage;
import dev.atlas.ledger.application.EntryPage;
import dev.atlas.ledger.application.GetBalance;
import dev.atlas.ledger.application.GetTrialBalance;
import dev.atlas.ledger.application.ListAccounts;
import dev.atlas.ledger.application.ListEntries;
import dev.atlas.ledger.application.OpenAccount;
import dev.atlas.ledger.application.PostEntry;
import dev.atlas.ledger.application.PostResult;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.Money;
import dev.atlas.ledger.domain.Owner;
import dev.atlas.ledger.domain.TrialBalance;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Currency;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

public final class LedgerGrpcService extends LedgerServiceGrpc.LedgerServiceImplBase {

    private final GetBalance getBalance;
    private final OpenAccount openAccount;

    private final PostEntry postEntry;

    private final ListEntries listEntries;
    private final GetTrialBalance getTrialBalance;

    private final ListAccounts listAccounts;

    public LedgerGrpcService(
            GetBalance getBalance,
            OpenAccount openAccount,
            PostEntry postEntry,
            ListEntries listEntries,
            GetTrialBalance getTrialBalance,
            ListAccounts listAccounts) {
        this.listAccounts = listAccounts;
        this.postEntry = postEntry;
        this.listEntries = listEntries;
        this.getTrialBalance = getTrialBalance;
        this.getBalance = getBalance;
        this.openAccount = openAccount;
    }

    /** Who is calling, as {@link TokenInterceptor} found it. Without the interceptor no method runs. */
    private static Caller caller() {
        return Objects.requireNonNull(TokenInterceptor.CALLER.get(), "No token check ran before this call");
    }

    @Override
    public void getBalance(GetBalanceRequest request, StreamObserver<GetBalanceResponse> response) {
        answer(
                "GetBalance",
                response,
                () -> AccountId.parse(request.getAccountId()),
                id -> toResponse(getBalance.getBalance(caller(), id)));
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

    @Override
    public void listEntries(ListEntriesRequest request, StreamObserver<ListEntriesResponse> response) {
        record Query(Optional<AccountId> accountId, Optional<EntryId> cursor) {}
        answer(
                "ListEntries",
                response,
                () -> new Query(
                        optional(request.getAccountId()).map(AccountId::parse),
                        optional(request.getCursor()).map(EntryId::parse)),
                query -> toResponse(listEntries.list(caller(), query.accountId(), request.getLimit(), query.cursor())));
    }

    @Override
    public void trialBalance(TrialBalanceRequest request, StreamObserver<TrialBalanceResponse> response) {
        answer("TrialBalance", response, () -> request, ignored -> toResponse(getTrialBalance.trialBalance(caller())));
    }

    @Override
    public void listAccounts(ListAccountsRequest request, StreamObserver<ListAccountsResponse> response) {
        record Query(Optional<String> ownerRef, Optional<AccountType> type, Optional<AccountId> cursor) {}
        answer(
                "ListAccounts",
                response,
                () -> new Query(
                        optional(request.getOwnerRef()).map(LedgerGrpcService::storable),
                        optional(request.getType()).map(AccountType::valueOf),
                        optional(request.getCursor()).map(AccountId::parse)),
                query -> toResponse(listAccounts.list(
                        caller(), query.ownerRef(), query.type(), request.getLimit(), query.cursor())));
    }

    // The database cannot compare a NUL, and the failure would read as a defect of the ledger.
    private static String storable(String ownerRef) {
        if (ownerRef.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Text has a character that cannot be stored");
        }
        return ownerRef;
    }

    private static ListAccountsResponse toResponse(AccountPage page) {
        var response = ListAccountsResponse.newBuilder()
                .setNextCursor(page.nextCursor().map(AccountId::toString).orElse(""));
        for (var listed : page.accounts()) {
            var account = listed.account();
            var marketplaceId = account.owner() instanceof Owner.Marketplace owner
                    ? owner.id().toString()
                    : "";
            response.addAccounts(dev.atlas.contracts.ledger.v1.Account.newBuilder()
                    .setId(account.id().toString())
                    .setMarketplaceId(marketplaceId)
                    .setType(account.type().name())
                    .setOwnerRef(listed.ownerRef())
                    .setBalance(toMessage(account.balance())));
        }
        return response.build();
    }

    private static ListEntriesResponse toResponse(EntryPage page) {
        return ListEntriesResponse.newBuilder()
                .addAllEntries(page.entries().stream().map(EntryMessages::entry).toList())
                .setNextCursor(page.nextCursor().map(EntryId::toString).orElse(""))
                .build();
    }

    private static TrialBalanceResponse toResponse(TrialBalance balance) {
        return TrialBalanceResponse.newBuilder()
                .setTotalDebits(toMessage(balance.totalDebits()))
                .setTotalCredits(toMessage(balance.totalCredits()))
                .setDifference(toMessage(balance.difference()))
                .build();
    }

    private static dev.atlas.contracts.ledger.v1.Money toMessage(Money money) {
        return dev.atlas.contracts.ledger.v1.Money.newBuilder()
                .setAmountMinor(money.amountMinor())
                .setCurrency(money.currency().getCurrencyCode())
                .build();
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
        // Work whose caller has given up is not started (architecture, section 7.3). Nothing is cancelled once it has
        // started: a deadline never cuts a commit short.
        var deadline = Context.current().getDeadline();
        if (deadline != null && deadline.isExpired()) {
            response.onError(Status.DEADLINE_EXCEEDED
                    .withDescription("The deadline passed before the work began")
                    .asRuntimeException());
            return;
        }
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
        return optional(id).map(MarketplaceId::parse);
    }

    private static Optional<String> optional(String text) {
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    private static GetBalanceResponse toResponse(Account account) {
        return GetBalanceResponse.newBuilder()
                .setAccountId(account.id().toString())
                .setType(account.type().name())
                .setBalance(toMessage(account.balance()))
                .build();
    }
}
