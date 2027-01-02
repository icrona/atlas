package httpadapter

import (
	"net/http"

	"github.com/icrona/atlas/libs/go/tracing"

	"github.com/icrona/atlas/services/edge-api/internal/gen/api"
)

// retryAfterSeconds matches the longest wait before the ledger client reconnects.
const retryAfterSeconds = "2"

// overloadedRetryAfterSeconds is short: load is shed per call, and the next one may well get through.
const overloadedRetryAfterSeconds = "1"

// traceHeader is the response header with the trace id of the request.
const traceHeader = "X-Trace-Id"

// withTraceHeader sets X-Trace-Id before the answer is written. It goes inside the handler that starts the server
// span.
func withTraceHeader(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if id := tracing.TraceID(r.Context()); id != "" {
			w.Header().Set(traceHeader, id)
		}
		next.ServeHTTP(w, r)
	})
}

func newProblem(r *http.Request, status int, code api.ErrorCode, detail string) api.Problem {
	instance := r.URL.EscapedPath()
	return api.Problem{
		Type:     "about:blank",
		Title:    http.StatusText(status),
		Status:   status,
		Detail:   &detail,
		Instance: &instance,
		Code:     code,
		TraceId:  tracing.TraceID(r.Context()),
	}
}

func writeProblem(w http.ResponseWriter, r *http.Request, status int, code api.ErrorCode, detail string) {
	writeJSON(w, status, "application/problem+json", newProblem(r, status, code, detail))
}

// writeInvalidAccountID answers VALIDATION_FAILED for the id in the path.
func writeInvalidAccountID(w http.ResponseWriter, r *http.Request) {
	writeFieldError(w, r, "accountId", "must be a UUID")
}

// writeFieldError answers VALIDATION_FAILED, which also lists the fields that do not fit.
func writeFieldError(w http.ResponseWriter, r *http.Request, field, text string) {
	problem := newProblem(r, http.StatusBadRequest, api.ErrorCodeVALIDATIONFAILED, "The request does not fit the contract.")
	problem.Errors = &[]struct {
		Field   string `json:"field"`
		Problem string `json:"problem"`
	}{{Field: field, Problem: text}}
	writeJSON(w, http.StatusBadRequest, "application/problem+json", problem)
}
