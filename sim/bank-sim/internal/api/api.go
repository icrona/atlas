// Package api is the simulator's own HTTP API: a buyer's transfer, the faults and the health checks.
package api

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/icrona/atlas/sim/bank-sim/internal/bank"
	"github.com/icrona/atlas/sim/bank-sim/internal/store"
)

// maxBody is the largest body read, as on Atlas's side.
const maxBody = 64 << 10

type handler struct {
	store  *store.Store
	now    func() time.Time
	logger *slog.Logger
}

// New returns the API. ready says why the simulator cannot work, or nil.
func New(s *store.Store, now func() time.Time, ready func() error, logger *slog.Logger) http.Handler {
	h := handler{s, now, logger}
	mux := http.NewServeMux()
	traced := func(pattern string, f http.HandlerFunc) {
		mux.Handle(pattern, otelhttp.NewHandler(f, pattern))
	}
	traced("POST /transfers", h.createTransfer)
	traced("PUT /faults", h.setFaults)
	traced("GET /faults", h.getFaults)
	mux.HandleFunc("GET /livez", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if err := ready(); err != nil {
			h.fail(w, r, http.StatusServiceUnavailable, "NOT_READY", err.Error())
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	return mux
}

func (h handler) createTransfer(w http.ResponseWriter, r *http.Request) {
	var request bank.Transfer
	if !h.read(w, r, &request) {
		return
	}
	if err := request.Validate(); err != nil {
		h.fail(w, r, http.StatusBadRequest, "VALIDATION_FAILED", err.Error())
		return
	}
	receipt, err := h.store.CreateTransfer(request, h.now())
	switch {
	case errors.Is(err, bank.ErrReferenceConflict):
		h.fail(w, r, http.StatusConflict, "REFERENCE_CONFLICT", err.Error())
	case errors.Is(err, bank.ErrUnknownReference):
		h.fail(w, r, http.StatusBadRequest, "VALIDATION_FAILED", err.Error())
	case err != nil:
		h.internal(w, r, err)
	default:
		h.logger.InfoContext(r.Context(), "transfer stored",
			"bank_reference", receipt.BankReference, "message_id", receipt.MessageID)
		h.write(w, r, http.StatusCreated, receipt)
	}
}

// setFaults replaces all faults: a fault that the body does not name is off.
func (h handler) setFaults(w http.ResponseWriter, r *http.Request) {
	var faults bank.Faults
	if !h.read(w, r, &faults) {
		return
	}
	if err := faults.Validate(); err != nil {
		h.fail(w, r, http.StatusBadRequest, "VALIDATION_FAILED", err.Error())
		return
	}
	if err := h.store.SetFaults(faults); err != nil {
		h.internal(w, r, err)
		return
	}
	h.logger.InfoContext(r.Context(), "faults set", "duplicate", faults.Duplicate,
		"delay_seconds", faults.DelaySeconds, "reverse_order", faults.ReverseOrder)
	h.write(w, r, http.StatusOK, faults)
}

func (h handler) getFaults(w http.ResponseWriter, r *http.Request) {
	faults, err := h.store.Faults()
	if err != nil {
		h.internal(w, r, err)
		return
	}
	h.write(w, r, http.StatusOK, faults)
}

// read decodes one JSON object with known fields only, so that a misspelt field is not silently ignored.
func (h handler) read(w http.ResponseWriter, r *http.Request, into any) bool {
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBody))
	decoder.DisallowUnknownFields()
	err := decoder.Decode(into)
	if err == nil {
		if _, err = decoder.Token(); errors.Is(err, io.EOF) {
			return true
		}
	}
	// The decoder's own text is not returned or logged: it can repeat a part of the body.
	h.fail(w, r, http.StatusBadRequest, "VALIDATION_FAILED", "the body is not the expected JSON object")
	return false
}

func (h handler) internal(w http.ResponseWriter, r *http.Request, err error) {
	h.logger.ErrorContext(r.Context(), "request failed", "error", err.Error())
	h.fail(w, r, http.StatusInternalServerError, "INTERNAL", "the simulator failed")
}

func (h handler) fail(w http.ResponseWriter, r *http.Request, status int, code, detail string) {
	h.write(w, r, status, map[string]string{"code": code, "detail": detail})
}

func (h handler) write(w http.ResponseWriter, r *http.Request, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(body); err != nil {
		h.logger.WarnContext(r.Context(), "writing an answer", "error", err.Error())
	}
}
