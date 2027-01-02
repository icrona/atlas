package dev.atlas.ledger.adapter.in.grpc;

import com.google.protobuf.Any;
import com.google.rpc.ErrorInfo;
import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.LedgerOverloadedException;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.MissingPartitionException;
import dev.atlas.ledger.application.RequestRefusedException;
import dev.atlas.ledger.application.UnknownAccountException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What a failure is on the wire (milestone 2 brief, the error table). The detail code travels in an ErrorInfo. */
final class GrpcFailures {

    private static final Logger log = LoggerFactory.getLogger(GrpcFailures.class);
    private static final String DOMAIN = "atlas.ledger";

    private GrpcFailures() {}

    static StatusRuntimeException invalid(String detail) {
        return withCode(Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED", detail);
    }

    static StatusRuntimeException of(String method, RuntimeException failure) {
        return switch (failure) {
            case RequestRefusedException refused -> refused(refused);
            case UnknownAccountException unknown -> withCode(Status.Code.NOT_FOUND, "NOT_FOUND", unknown.getMessage());
            case LedgerBusyException busy -> {
                log.warn("{} gave up waiting in the database", method, busy);
                yield withCode(Status.Code.ABORTED, "RESOURCE_BUSY", busy.getMessage());
            }
            case LedgerOverloadedException overloaded -> {
                log.warn("{} was turned away: no database connection in time", method);
                yield withCode(Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED", overloaded.getMessage());
            }
            case LedgerStoreUnavailableException unavailable -> {
                log.warn("{} could not reach the ledger store", method, unavailable);
                yield Status.UNAVAILABLE
                        .withDescription(unavailable.getMessage())
                        .asRuntimeException();
            }
            case MissingPartitionException missing -> {
                log.error("{} found no partition for the month of a new entry", method, missing);
                yield Status.UNAVAILABLE.withDescription(missing.getMessage()).asRuntimeException();
            }
            default -> {
                log.error("{} failed", method, failure);
                yield Status.INTERNAL.withDescription("Internal error").asRuntimeException();
            }
        };
    }

    private static StatusRuntimeException refused(RequestRefusedException refused) {
        var detail = refused.getMessage();
        return switch (refused.reason()) {
            case VALIDATION_FAILED -> invalid(detail);
            case IDEMPOTENCY_CONFLICT -> withCode(Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT", detail);
            case BANK_REFERENCE_ALREADY_RECORDED ->
                withCode(Status.Code.FAILED_PRECONDITION, "BANK_REFERENCE_ALREADY_RECORDED", detail);
            case NET_CHANGED -> withCode(Status.Code.FAILED_PRECONDITION, "NET_CHANGED", detail);
            case UNKNOWN_ACCOUNT, UNKNOWN_ENTRY -> withCode(Status.Code.NOT_FOUND, "NOT_FOUND", detail);
            case FORBIDDEN -> withCode(Status.Code.PERMISSION_DENIED, "FORBIDDEN", detail);
        };
    }

    private static StatusRuntimeException withCode(Status.Code code, String reason, String detail) {
        return StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                .setCode(code.value())
                .setMessage(detail)
                .addDetails(Any.pack(ErrorInfo.newBuilder()
                        .setDomain(DOMAIN)
                        .setReason(reason)
                        .build()))
                .build());
    }
}
