package httpadapter

import "net/http"

// NewOps returns the handler of the operations port.
func NewOps(stopping func() bool) http.Handler {
	mux := http.NewServeMux()
	// Liveness checks nothing else, so that a ledger outage does not restart edge-api.
	mux.HandleFunc("GET /livez", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, _ *http.Request) {
		if stopping() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	return mux
}
