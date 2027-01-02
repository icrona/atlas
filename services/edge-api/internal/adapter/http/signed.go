package httpadapter

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"

	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/trace"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/gen/api"
)

// The headers of a signed request (system design, section 1).
const (
	headerKeyID         = "Atlas-Key-Id"
	headerSignature     = "Atlas-Signature"
	headerIdempotency   = "Idempotency-Key"
	headerBankMessageID = "Bank-Message-Id"
)

// maxBody is the largest request body (limits). It is checked before the signature.
const maxBody = 64 << 10

type callerKey struct{}

// CallerFrom returns who signed the request. There is none outside a guarded route.
func CallerFrom(ctx context.Context) (app.Caller, bool) {
	caller, ok := ctx.Value(callerKey{}).(app.Caller)
	return caller, ok
}

// Guard puts a signature check in front of a handler.
type Guard func(http.Handler) http.Handler

// MarketplaceGuard lets a request through when a marketplace's key signed it. The handler finds the caller with
// CallerFrom, and reads the body that was checked.
//
// A refusal is logged with its reason, and with the key id of the row when a key was found. Nothing of the headers or
// the body is logged.
func MarketplaceGuard(auth *app.Authenticator, logger *slog.Logger) Guard {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ctx, cancel := context.WithTimeout(r.Context(), app.RequestDeadline)
			defer cancel()
			r = r.WithContext(ctx)

			signed, ok := readSigned(w, r, logger)
			if !ok {
				return
			}
			keyID, one := single(r.Header, headerKeyID)
			if !one {
				keyID = ""
			}
			idempotencyKey, one := single(r.Header, headerIdempotency)
			if !one && len(r.Header.Values(headerIdempotency)) > 1 {
				writeFieldError(w, r, headerIdempotency, "must be sent once")
				return
			}
			// A header that is there and empty does not have the form of a key.
			if one && idempotencyKey == "" && r.Method != http.MethodGet && r.Method != http.MethodHead {
				writeFieldError(w, r, headerIdempotency, (&app.SlotError{Header: headerIdempotency}).Error())
				return
			}

			caller, err := auth.Authenticate(r.Context(), keyID, idempotencyKey, signed)
			if err != nil {
				refuse(w, r, logger, err)
				return
			}
			trace.SpanFromContext(r.Context()).SetAttributes(
				attribute.String("atlas.marketplace_id", caller.MarketplaceID))
			next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), callerKey{}, caller)))
		})
	}
}

// BankGuard lets a request through when the bank signed it.
func BankGuard(bank *app.BankSignature, logger *slog.Logger) Guard {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			signed, ok := readSigned(w, r, logger)
			if !ok {
				return
			}
			messageID, one := single(r.Header, headerBankMessageID)
			if !one {
				messageID = ""
			}
			if err := bank.Verify(signed, messageID); err != nil {
				refuse(w, r, logger, err)
				return
			}
			next.ServeHTTP(w, r)
		})
	}
}

// readSigned reads the body, within its limit, and collects what was signed. The handler behind gets the same bytes.
func readSigned(w http.ResponseWriter, r *http.Request, logger *slog.Logger) (app.SignedRequest, bool) {
	var body []byte
	var err error
	if r.ContentLength > maxBody {
		err = &http.MaxBytesError{Limit: maxBody}
	} else {
		body, err = io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	}
	var tooLarge *http.MaxBytesError
	switch {
	case errors.As(err, &tooLarge):
		writeProblem(w, r, http.StatusRequestEntityTooLarge, api.ErrorCodePAYLOADTOOLARGE, "The body is over 64 KB.")
		return app.SignedRequest{}, false
	case err != nil:
		logger.LogAttrs(r.Context(), slog.LevelDebug, "reading the body", slog.String("error", err.Error()))
		writeFieldError(w, r, "body", "could not be read")
		return app.SignedRequest{}, false
	}
	r.Body = io.NopCloser(bytes.NewReader(body))

	signature, one := single(r.Header, headerSignature)
	if !one {
		signature = ""
	}
	// RequestURI is the target exactly as it was sent: a decoded and re-encoded path could differ from what was signed.
	return app.SignedRequest{Method: r.Method, PathWithQuery: r.RequestURI, Signature: signature, Body: body}, true
}

// single returns a header that was sent exactly once. Of two values, a later reader could take the other one.
func single(header http.Header, name string) (string, bool) {
	values := header.Values(name)
	if len(values) != 1 {
		return "", false
	}
	return values[0], true
}

// refuse answers a request that the signature check did not let through.
func refuse(w http.ResponseWriter, r *http.Request, logger *slog.Logger, err error) {
	attrs := []slog.Attr{slog.String("method", r.Method), slog.String("path", r.URL.Path)}
	var refusal *app.Refusal
	level := slog.LevelInfo
	var slot *app.SlotError
	var answer func()
	switch {
	case errors.As(err, &refusal):
		attrs = append(attrs, slog.String("reason", refusal.Reason))
		if refusal.KeyID != "" {
			attrs = append(attrs, slog.String("key_id", refusal.KeyID))
		}
	case errors.As(err, &slot):
		attrs = append(attrs, slog.String("reason", "a header cannot fill the key's place"))
	default:
		// A failure of Atlas or of something it needs: its text is what an operator reads.
		attrs = append(attrs, slog.String("reason", "the check could not be made"), slog.String("error", err.Error()))
	}
	switch {
	case errors.Is(err, app.ErrInvalidSignature):
		answer = func() {
			writeProblem(w, r, http.StatusUnauthorized, api.ErrorCodeINVALIDSIGNATURE, "The signature is not valid.")
		}
	case errors.As(err, &slot):
		answer = func() { writeFieldError(w, r, slot.Header, slot.Error()) }
	case errors.Is(err, app.ErrMarketplaceSuspended):
		answer = func() {
			writeProblem(w, r, http.StatusForbidden, api.ErrorCodeMARKETPLACESUSPENDED,
				"The marketplace is suspended.")
		}
	case errors.Is(r.Context().Err(), context.Canceled):
		// A caller who hung up is no failure of Atlas. Nobody receives the status; the metrics do.
		logger.LogAttrs(r.Context(), slog.LevelDebug, "the caller went away", attrs...)
		w.WriteHeader(statusClientClosedRequest)
		return
	case errors.Is(r.Context().Err(), context.DeadlineExceeded):
		level = slog.LevelWarn
		answer = func() {
			writeProblem(w, r, http.StatusGatewayTimeout, api.ErrorCodeDEADLINEEXCEEDED, "The request took too long.")
		}
	case errors.Is(err, app.ErrOverloaded):
		level = slog.LevelWarn
		answer = func() {
			w.Header().Set("Retry-After", overloadedRetryAfterSeconds)
			writeProblem(w, r, http.StatusServiceUnavailable, api.ErrorCodeOVERLOADED, "The service is busy.")
		}
	case errors.Is(err, app.ErrUnavailable):
		level = slog.LevelWarn
		answer = func() {
			w.Header().Set("Retry-After", retryAfterSeconds)
			writeProblem(w, r, http.StatusServiceUnavailable, api.ErrorCodeUNAVAILABLE,
				"The request cannot be checked now.")
		}
	default:
		level = slog.LevelError
		answer = func() {
			writeProblem(w, r, http.StatusInternalServerError, api.ErrorCodeINTERNAL, "Something went wrong.")
		}
	}
	logger.LogAttrs(r.Context(), level, "request refused", attrs...)
	answer()
}
