package dev.atlas.ledger.adapter.in.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.GetBalanceRequest;
import dev.atlas.contracts.ledger.v1.GetBalanceResponse;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ExpiredDeadlineTest {

    // A client does not send a call whose deadline has passed, so the server's context is made here.
    @Test
    void aCallWhoseDeadlineHasPassedIsRefusedBeforeAnyWork() {
        var service = new LedgerGrpcService(
                (caller, id) -> {
                    throw new AssertionError("No work is started");
                },
                null,
                null,
                null,
                null,
                null);
        var failure = new AtomicReference<Throwable>();

        try (var scheduler = Executors.newSingleThreadScheduledExecutor();
                var expired = Context.current().withDeadlineAfter(-1, TimeUnit.SECONDS, scheduler)) {
            expired.run(() -> service.getBalance(
                    GetBalanceRequest.newBuilder()
                            .setAccountId("00000000-0000-7000-8000-000000000001")
                            .build(),
                    new StreamObserver<GetBalanceResponse>() {
                        @Override
                        public void onNext(GetBalanceResponse value) {
                            throw new AssertionError("No answer");
                        }

                        @Override
                        public void onError(Throwable error) {
                            failure.set(error);
                        }

                        @Override
                        public void onCompleted() {
                            throw new AssertionError("No answer");
                        }
                    }));
        }

        assertThat(Status.fromThrowable(failure.get()).getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    }
}
