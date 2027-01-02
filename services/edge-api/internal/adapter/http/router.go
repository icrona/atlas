package httpadapter

import (
	"net/http"
	"strings"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
)

// router sends each route to the mux of its area. The signed areas have a mux of their own behind their guard: a more
// specific pattern wins on one mux, so a guard on a catch-all beside the routes would be skipped by every route added
// later. The generated code registers on a router, so a new route lands behind its guard by its path alone.
type router struct {
	root, marketplace, bank *http.ServeMux
}

// newRouter mounts each area behind its guard. An area without a guard is not mounted at all: its routes cannot be
// reached, and its paths are as unknown as any other.
func newRouter(guards Guards, notFound http.Handler) router {
	m := router{root: http.NewServeMux(), marketplace: http.NewServeMux(), bank: http.NewServeMux()}
	m.root.Handle("/", notFound)
	mount := func(guard Guard, area *http.ServeMux, prefix string) {
		// Inside the guard, so that the span is named after the route and not after the prefix.
		for _, pattern := range []string{prefix, prefix + "/"} {
			area.Handle(pattern, notFound)
		}
		if guard == nil {
			return
		}
		guarded := guard(otelhttp.RouteMiddleware(area))
		m.root.Handle(prefix, guarded)
		m.root.Handle(prefix+"/", guarded)
	}
	mount(guards.Marketplace, m.marketplace, "/v1")
	mount(guards.Bank, m.bank, "/bank/v1")
	return m
}

// HandleFunc registers a pattern, "[METHOD ]/path", on the mux of its area.
func (m router) HandleFunc(pattern string, handler func(http.ResponseWriter, *http.Request)) {
	path := pattern[strings.Index(pattern, "/"):]
	switch {
	case path == "/v1" || strings.HasPrefix(path, "/v1/"):
		m.marketplace.HandleFunc(pattern, handler)
	case path == "/bank/v1" || strings.HasPrefix(path, "/bank/v1/"):
		m.bank.HandleFunc(pattern, handler)
	default:
		m.root.HandleFunc(pattern, handler)
	}
}

func (m router) ServeHTTP(w http.ResponseWriter, r *http.Request) { m.root.ServeHTTP(w, r) }
