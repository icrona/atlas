package httpadapter

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"

	"go.yaml.in/yaml/v3"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

var discard = slog.New(slog.NewJSONHandler(io.Discard, nil))

// noKeys is a key store with no key in it: only a signed request ever gets as far as asking.
type noKeys struct{ err error }

func (k noKeys) FindKey(context.Context, string) (app.KeyRecord, error) {
	if k.err != nil {
		return app.KeyRecord{}, k.err
	}
	return app.KeyRecord{}, app.ErrNotFound
}

func (noKeys) TouchKey(context.Context, string, string) error { return nil }

func testGuards() Guards {
	return Guards{
		Marketplace: MarketplaceGuard(app.NewAuthenticator(noKeys{}, nil, time.Now, discard), discard),
		Bank:        BankGuard(app.NewBankSignature([]byte("s"), time.Now), discard),
	}
}

// operations are the routes of the contract under the signed areas, as "METHOD /path".
func operations(t *testing.T) []string {
	t.Helper()
	raw, err := os.ReadFile("../../../../../contracts/openapi/edge-api.yaml")
	if err != nil {
		t.Fatal(err)
	}
	var contract struct {
		Paths map[string]map[string]any `yaml:"paths"`
	}
	if err := yaml.Unmarshal(raw, &contract); err != nil {
		t.Fatal(err)
	}
	var found []string
	for path, item := range contract.Paths {
		if !strings.HasPrefix(path, "/v1/") && !strings.HasPrefix(path, "/bank/v1/") {
			continue
		}
		for key := range item {
			switch method := strings.ToUpper(key); method {
			case http.MethodGet, http.MethodPost, http.MethodPut, http.MethodPatch, http.MethodDelete:
				found = append(found, method+" "+path)
			}
		}
	}
	if len(found) < 9 {
		t.Fatalf("the contract has %d signed operations: %v", len(found), found)
	}
	return found
}

var parameter = regexp.MustCompile(`\{[^}]+\}`)

// unsigned is the answer to an operation called with no signature.
func unsigned(handler http.Handler, operation string) int {
	method, path, _ := strings.Cut(operation, " ")
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, httptest.NewRequestWithContext(context.Background(), method,
		parameter.ReplaceAllString(path, "0190a000-0000-7000-8000-000000000001"), nil))
	return w.Code
}

// 401 and not 404, also for a route that is not served yet: an unsigned caller learns nothing about which paths exist.
func TestSlice8EveryOperationOfTheContractNeedsASignature(t *testing.T) {
	handler := NewAPI(app.NewBalances(&fakeLedger{}), true, testGuards(), discard)
	for _, operation := range operations(t) {
		if got := unsigned(handler, operation); got != http.StatusUnauthorized {
			t.Errorf("%s unsigned: %d", operation, got)
		}
	}
}

// The generated code registers each route as this test does. A route that is served later must not get past the guard.
func TestSlice8ARouteRegisteredLaterIsBehindItsGuard(t *testing.T) {
	reached := func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) }
	notFound := http.NotFoundHandler()
	guarded, open := newRouter(testGuards(), notFound), newRouter(Guards{}, notFound)
	for _, operation := range operations(t) {
		guarded.HandleFunc(operation, reached)
		open.HandleFunc(operation, reached)
	}
	for _, operation := range operations(t) {
		if got := unsigned(guarded, operation); got != http.StatusUnauthorized {
			t.Errorf("%s unsigned: %d", operation, got)
		}
		// Without a guard the area is not there: a route in it cannot be reached at all.
		if got := unsigned(open, operation); got != http.StatusNotFound {
			t.Errorf("%s without a guard: %d", operation, got)
		}
	}
}

func TestSlice8TheQueryReachesTheRouteAndNotTheSpan(t *testing.T) {
	spans := recordSpans(t)
	var seen, signed string
	handler := NewAPI(app.NewBalances(&fakeLedger{}), true, Guards{Marketplace: func(http.Handler) http.Handler {
		return http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
			seen, signed = r.URL.RawQuery, r.RequestURI
		})
	}}, discard)

	handler.ServeHTTP(httptest.NewRecorder(), httptest.NewRequestWithContext(context.Background(), http.MethodGet,
		"/v1/payments?seller_id=someone", nil))

	if seen != "seller_id=someone" || signed != "/v1/payments?seller_id=someone" {
		t.Errorf("the route saw %q of %q", seen, signed)
	}
	if len(spans.Ended()) != 1 {
		t.Fatalf("%d spans", len(spans.Ended()))
	}
	for _, attribute := range spans.Ended()[0].Attributes() {
		if attribute.Key == "url.query" || strings.Contains(attribute.Value.String(), "someone") {
			t.Errorf("the span holds %s=%s", attribute.Key, attribute.Value.String())
		}
	}
}

// A caller who hangs up, or a request past its deadline, is not a defect and not an unavailable database.
func TestSlice8ACancelledOrExpiredCheckIsNotADefect(t *testing.T) {
	var log strings.Builder
	logger := slog.New(slog.NewJSONHandler(&log, &slog.HandlerOptions{Level: slog.LevelInfo}))
	cancelled, cancel := context.WithCancel(context.Background())
	cancel()
	expired, stop := context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer stop()

	for _, tc := range []struct {
		ctx    context.Context
		status int
	}{{cancelled, statusClientClosedRequest}, {expired, http.StatusGatewayTimeout}} {
		log.Reset()
		keys := noKeys{err: tc.ctx.Err()}
		guard := MarketplaceGuard(app.NewAuthenticator(keys, nil, time.Now, logger), logger)
		r := httptest.NewRequestWithContext(tc.ctx, http.MethodGet, "/v1/sellers", nil)
		r.Header.Set("Atlas-Key-Id", domain.NewKeyID())
		r.Header.Set("Atlas-Signature", domain.Sign([]byte("s"), time.Now(),
			domain.SignedMessage{Method: "GET", PathWithQuery: "/v1/sellers"}))
		w := httptest.NewRecorder()

		guard(http.NotFoundHandler()).ServeHTTP(w, r)

		if w.Code != tc.status {
			t.Errorf("status %d, want %d", w.Code, tc.status)
		}
		if strings.Contains(log.String(), `"level":"ERROR"`) {
			t.Errorf("an error in the log: %s", log.String())
		}
		if tc.status == statusClientClosedRequest && log.Len() != 0 {
			t.Errorf("logged above debug: %s", log.String())
		}
	}
}
