package httpadapter

import (
	"context"
	"net/http"

	"github.com/icrona/atlas/services/edge-api/internal/gen/api"
)

// retryAfterSeconds matches the longest wait before the ledger client reconnects.
const retryAfterSeconds = "2"

// traceID is the id that error bodies carry. It is empty for now: the X-Trace-Id header and the real id arrive
// with the owner's issue (milestone 1, "Built by the owner") and with telemetry (slice 6).
// The span context is now available from the request context (go.opentelemetry.io/otel/trace).
func traceID(context.Context) string {
	return ""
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
		TraceId:  traceID(r.Context()),
	}
}

func writeProblem(w http.ResponseWriter, r *http.Request, status int, code api.ErrorCode, detail string) {
	writeJSON(w, status, "application/problem+json", newProblem(r, status, code, detail))
}

// writeInvalidAccountID answers VALIDATION_FAILED, which also lists the fields that do not fit.
func writeInvalidAccountID(w http.ResponseWriter, r *http.Request) {
	problem := newProblem(r, http.StatusBadRequest, api.VALIDATIONFAILED, "The request does not fit the contract.")
	problem.Errors = &[]struct {
		Field   string `json:"field"`
		Problem string `json:"problem"`
	}{{Field: "accountId", Problem: "must be a UUID"}}
	writeJSON(w, http.StatusBadRequest, "application/problem+json", problem)
}
