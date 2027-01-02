package dev.atlas.payments.adapter.in.grpc;

import com.google.protobuf.Any;
import com.google.rpc.BadRequest;
import com.google.rpc.ErrorInfo;
import dev.atlas.payments.application.LedgerException;
import dev.atlas.payments.application.PaymentsBusyException;
import dev.atlas.payments.application.PaymentsOverloadedException;
import dev.atlas.payments.application.PaymentsStoreUnavailableException;
import dev.atlas.payments.application.RequestRefusedException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What a failure is on the wire (milestone 3a-1 brief, the error table). The detail code travels in an ErrorInfo, and
 * the field errors of a refused request in a BadRequest beside it.
 */
final class GrpcFailures {

    private static final Logger log = LoggerFactory.getLogger(GrpcFailures.class);
    private static final String DOMAIN = "atlas.payments";

    private GrpcFailures() {}

    static StatusRuntimeException invalid(List<BadRequest.FieldViolation> violations) {
        var detail = violations.stream()
                .map(violation -> violation.getField() + ": " + violation.getDescription())
                .collect(Collectors.joining("; "));
        return StatusProto.toStatusRuntimeException(status(Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED", detail)
                .addDetails(Any.pack(BadRequest.newBuilder()
                        .addAllFieldViolations(violations)
                        .build()))
                .build());
    }

    static StatusRuntimeException of(String method, RuntimeException failure) {
        return switch (failure) {
            case RequestRefusedException refused ->
                switch (refused.reason()) {
                    case NOT_FOUND -> withCode(Status.Code.NOT_FOUND, "NOT_FOUND", refused.getMessage());
                    case FORBIDDEN -> withCode(Status.Code.PERMISSION_DENIED, "FORBIDDEN", refused.getMessage());
                    case INVALID_STATE ->
                        withCode(Status.Code.FAILED_PRECONDITION, "INVALID_STATE", refused.getMessage());
                };
            case LedgerException ledger -> ledger(method, ledger);
            case PaymentsBusyException busy -> {
                log.warn("{} gave up waiting in the database", method, busy);
                yield withCode(Status.Code.ABORTED, "RESOURCE_BUSY", busy.getMessage());
            }
            case PaymentsOverloadedException overloaded -> {
                log.warn("{} was turned away: no database connection in time", method);
                yield withCode(Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED", overloaded.getMessage());
            }
            case PaymentsStoreUnavailableException unavailable -> {
                log.warn("{} could not reach the payments database", method, unavailable);
                yield Status.UNAVAILABLE
                        .withDescription(unavailable.getMessage())
                        .asRuntimeException();
            }
            default -> {
                log.error("{} failed", method, failure);
                yield Status.INTERNAL.withDescription("Internal error").asRuntimeException();
            }
        };
    }

    // Registration is idempotent, so where the ledger may have acted the caller may repeat: UNAVAILABLE says so.
    private static StatusRuntimeException ledger(String method, LedgerException failure) {
        if (failure.outcome() == LedgerException.Outcome.DEFECT
                || failure.outcome() == LedgerException.Outcome.KEY_USED_DIFFERENTLY) {
            log.error("{} got an answer from the ledger that it must not", method, failure);
            return Status.INTERNAL.withDescription("Internal error").asRuntimeException();
        }
        log.warn("{} got no account from the ledger: {}", method, failure.getMessage());
        if (failure.outcome() == LedgerException.Outcome.OVERLOADED) {
            return withCode(Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED", "The ledger has too many calls in flight");
        }
        if (failure.deadlinePassed()) {
            return Status.DEADLINE_EXCEEDED
                    .withDescription("The ledger did not answer in time")
                    .asRuntimeException();
        }
        return Status.UNAVAILABLE.withDescription("The ledger gave no answer").asRuntimeException();
    }

    static StatusRuntimeException withCode(Status.Code code, String reason, String detail) {
        return StatusProto.toStatusRuntimeException(status(code, reason, detail).build());
    }

    private static com.google.rpc.Status.Builder status(Status.Code code, String reason, String detail) {
        return com.google.rpc.Status.newBuilder()
                .setCode(code.value())
                .setMessage(detail)
                .addDetails(Any.pack(ErrorInfo.newBuilder()
                        .setDomain(DOMAIN)
                        .setReason(reason)
                        .build()));
    }
}
