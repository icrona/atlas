package dev.atlas.ledger.adapter.in.grpc;

import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.contracts.ledger.v1.GetBalanceResponse;
import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import dev.atlas.ledger.application.GetBalance;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.UnknownAccountException;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LedgerGrpcService extends LedgerServiceGrpc.LedgerServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(LedgerGrpcService.class);

    private final GetBalance getBalance;

    public LedgerGrpcService(GetBalance getBalance) {
        this.getBalance = getBalance;
    }

    @Override
    public void getBalance(GetBalanceRequest request, StreamObserver<GetBalanceResponse> response) {
        AccountId id;
        try {
            id = AccountId.parse(request.getAccountId());
        } catch (IllegalArgumentException e) {
            fail(response, Status.INVALID_ARGUMENT.withDescription(e.getMessage()));
            return;
        }
        GetBalanceResponse answer;
        try {
            answer = toResponse(getBalance.getBalance(id));
        } catch (UnknownAccountException e) {
            fail(response, Status.NOT_FOUND.withDescription(e.getMessage()));
            return;
        } catch (LedgerStoreUnavailableException e) {
            log.warn("GetBalance could not reach the ledger store", e);
            fail(response, Status.UNAVAILABLE.withDescription(e.getMessage()));
            return;
        } catch (RuntimeException e) {
            log.error("GetBalance failed", e);
            fail(response, Status.INTERNAL.withDescription("Internal error"));
            return;
        }
        response.onNext(answer);
        response.onCompleted();
    }

    private static void fail(StreamObserver<?> response, Status status) {
        response.onError(status.asRuntimeException());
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
