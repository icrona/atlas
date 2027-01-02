package httpadapter

import (
	"context"
	"net/http"
	"time"
)

// readyTimeout keeps a database that does not answer from holding the probe.
const readyTimeout = 2 * time.Second

// NewOps returns the handler of the operations port. ready says whether what this instance cannot serve without is
// there; nil means that there is nothing of the kind.
func NewOps(stopping func() bool, ready func(context.Context) error) http.Handler {
	mux := http.NewServeMux()
	// Liveness checks nothing else, so that a ledger outage does not restart edge-api.
	mux.HandleFunc("GET /livez", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if stopping() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		if ready != nil {
			ctx, cancel := context.WithTimeout(r.Context(), readyTimeout)
			defer cancel()
			if ready(ctx) != nil {
				w.WriteHeader(http.StatusServiceUnavailable)
				return
			}
		}
		w.WriteHeader(http.StatusOK)
	})
	return mux
}
