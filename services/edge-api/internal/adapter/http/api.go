// Package httpadapter is what calls into edge-api over HTTP: the REST routes and the operations routes.
package httpadapter

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"

	openapi_types "github.com/oapi-codegen/runtime/types"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/google/uuid"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/gen/api"
)

// canonicalUUIDLength is the length of 8-4-4-4-12. The generated parser also takes braces, a URN prefix and no
// hyphens, which the contract does not.
const canonicalUUIDLength = 36

type server struct {
	balances *app.Balances
	logger   *slog.Logger
}

// Guards are the two signature checks. A nil one leaves its paths as unknown as any other.
type Guards struct {
	Marketplace, Bank Guard
}

// NewAPI returns the handler of the API port. The development routes exist only when devRoutes is true.
func NewAPI(balances *app.Balances, devRoutes bool, guards Guards, logger *slog.Logger) http.Handler {
	s := &server{balances: balances, logger: logger}
	// Every path nothing else claims, so that "no such route" is a problem body too.
	notFound := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		writeProblem(w, r, http.StatusNotFound, api.ErrorCodeNOTFOUND, "There is nothing at this path.")
	})
	mux := newRouter(guards, notFound)
	if devRoutes {
		api.HandlerWithOptions(s, api.StdHTTPServerOptions{
			BaseRouter: mux,
			ErrorHandlerFunc: func(w http.ResponseWriter, r *http.Request, _ error) {
				writeInvalidAccountID(w, r)
			},
		})
	}
	// A server span and the request metrics for every request on this port. The operations port has neither.
	// The route middleware is what puts http.route on the span: only the mux knows which pattern matched.
	return withoutQuery(otelhttp.NewHandler(withQuery(withTraceHeader(s.recover(otelhttp.RouteMiddleware(mux)))), "edge-api",
		otelhttp.WithRouteTracking(),
		// Every caller is outside: the trace starts here. A caller's traceparent is recorded as a link, never used as
		// the parent, so a caller cannot choose Atlas's trace ids (ADR-0015).
		otelhttp.WithPublicEndpointFn(func(*http.Request) bool { return true }),
	))
}

type queryKey struct{}

// withoutQuery keeps the query from the instrumentation, which would put it on the span as url.query. A query is the
// caller's text, and traces hold ids only. withQuery gives it back. RequestURI, which is what is signed, is untouched.
func withoutQuery(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.RawQuery == "" {
			next.ServeHTTP(w, r)
			return
		}
		url := *r.URL
		url.RawQuery = ""
		stripped := r.WithContext(context.WithValue(r.Context(), queryKey{}, r.URL.RawQuery))
		stripped.URL = &url
		next.ServeHTTP(w, stripped)
	})
}

func withQuery(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if query, ok := r.Context().Value(queryKey{}).(string); ok {
			// On this request and not a copy: the instrumentation reads the pattern the mux sets on it.
			url := *r.URL
			url.RawQuery = query
			r.URL = &url
		}
		next.ServeHTTP(w, r)
	})
}

// GetDevAccountBalance serves GET /dev/v1/accounts/{accountId}/balance.
func (s *server) GetDevAccountBalance(w http.ResponseWriter, r *http.Request, accountID openapi_types.UUID) {
	if len(r.PathValue("accountId")) != canonicalUUIDLength {
		writeInvalidAccountID(w, r)
		return
	}

	account, err := s.balances.Get(r.Context(), accountID.String())
	if err != nil {
		s.fail(w, r, err)
		return
	}
	id, err := uuid.Parse(account.ID)
	if err != nil {
		s.fail(w, r, err)
		return
	}
	// The contract type, not the protobuf message: its JSON leaves out an amount of zero.
	writeJSON(w, http.StatusOK, "application/json", api.AccountBalance{
		AccountId: id,
		Type:      account.Type,
		Balance:   api.Money{Amount: account.Balance.AmountMinor, Currency: account.Balance.Currency},
	})
}

// statusClientClosedRequest is what nginx records when the caller hangs up. Nobody receives it. It keeps such a
// request apart from the failures in the request metrics.
const statusClientClosedRequest = 499

func (s *server) fail(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(r.Context().Err(), context.Canceled):
		s.log(r, slog.LevelDebug, "the caller went away", err)
		w.WriteHeader(statusClientClosedRequest)
	case errors.Is(err, app.ErrNotFound):
		writeProblem(w, r, http.StatusNotFound, api.ErrorCodeNOTFOUND, "There is no account with this id.")
	case errors.Is(err, app.ErrInvalidArgument):
		writeInvalidAccountID(w, r)
	case errors.Is(err, app.ErrDeadlineExceeded):
		s.log(r, slog.LevelWarn, "the ledger did not answer in time", err)
		writeProblem(w, r, http.StatusGatewayTimeout, api.ErrorCodeDEADLINEEXCEEDED, "The request took too long.")
	case errors.Is(err, app.ErrUnavailable):
		s.log(r, slog.LevelWarn, "the ledger cannot be reached", err)
		w.Header().Set("Retry-After", retryAfterSeconds)
		writeProblem(w, r, http.StatusServiceUnavailable, api.ErrorCodeUNAVAILABLE, "The ledger cannot be reached.")
	case errors.Is(err, app.ErrOverloaded):
		s.log(r, slog.LevelWarn, "the ledger is shedding load", err)
		w.Header().Set("Retry-After", overloadedRetryAfterSeconds)
		writeProblem(w, r, http.StatusServiceUnavailable, api.ErrorCodeOVERLOADED, "The service is busy.")
	default:
		s.log(r, slog.LevelError, "the request failed", err)
		writeProblem(w, r, http.StatusInternalServerError, api.ErrorCodeINTERNAL, "Something went wrong.")
	}
}

// recover answers a panic with a problem body instead of a closed connection.
func (s *server) recover(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if v := recover(); v != nil {
				s.logger.LogAttrs(r.Context(), slog.LevelError, "panic", slog.Any("panic", v),
					slog.String("path", r.URL.Path))
				writeProblem(w, r, http.StatusInternalServerError, api.ErrorCodeINTERNAL, "Something went wrong.")
			}
		}()
		next.ServeHTTP(w, r)
	})
}

// log writes what went wrong. It never writes a request or response body.
func (s *server) log(r *http.Request, level slog.Level, message string, err error) {
	attrs := []slog.Attr{
		slog.String("method", r.Method), slog.String("path", r.URL.Path), slog.String("error", err.Error()),
	}
	if caller, ok := CallerFrom(r.Context()); ok {
		attrs = append(attrs, slog.String("marketplace_id", caller.MarketplaceID))
	}
	s.logger.LogAttrs(r.Context(), level, message, attrs...)
}

func writeJSON(w http.ResponseWriter, status int, contentType string, body any) {
	encoded, err := json.Marshal(body)
	if err != nil {
		// The bodies are plain structs of strings and numbers, so this cannot happen.
		http.Error(w, http.StatusText(http.StatusInternalServerError), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", contentType)
	w.WriteHeader(status)
	// A failed write means the client has gone. There is nobody left to tell.
	_, _ = w.Write(encoded)
}
