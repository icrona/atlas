package dev.atlas.ledger.adapter.in.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CallsInFlightCapTest {

    @Test
    void aCallWhoseStartThrowsAnErrorGivesItsPlaceBack() {
        var cap = new CallsInFlightCap(1);
        var refused = new ArrayList<Status>();
        ServerCallHandler<Object, Object> broken = (call, headers) -> {
            throw new AssertionError("an Error, not an exception");
        };
        var started = new ArrayList<Boolean>();
        ServerCallHandler<Object, Object> working = (call, headers) -> {
            started.add(true);
            return new ServerCall.Listener<>() {};
        };

        assertThatThrownBy(() -> cap.interceptCall(call(refused), new Metadata(), broken))
                .isInstanceOf(AssertionError.class);
        cap.interceptCall(call(refused), new Metadata(), working);

        assertThat(started).hasSize(1);
        assertThat(refused).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static ServerCall<Object, Object> call(List<Status> closed) {
        return new ServerCall<>() {
            @Override
            public void request(int messages) {}

            @Override
            public void sendHeaders(Metadata headers) {}

            @Override
            public void sendMessage(Object message) {}

            @Override
            public void close(Status status, Metadata trailers) {
                closed.add(status);
            }

            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public MethodDescriptor<Object, Object> getMethodDescriptor() {
                return (MethodDescriptor<Object, Object>)
                        (MethodDescriptor<?, ?>) LedgerServiceGrpc.getGetBalanceMethod();
            }
        };
    }
}
