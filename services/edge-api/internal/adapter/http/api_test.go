package httpadapter

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/config"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

const (
	accountID = "00000000-0000-7000-8000-000000000001"
	path      = "/dev/v1/accounts/" + accountID + "/balance"
)

type fakeLedger struct {
	account domain.Account
	err     error
	asked   []string
}

func (f *fakeLedger) Balance(_ context.Context, id string) (domain.Account, error) {
	f.asked = append(f.asked, id)
	return f.account, f.err
}

func get(t *testing.T, ledger app.Ledger, profile config.Profile, target string) *httptest.ResponseRecorder {
	t.Helper()
	handler := NewAPI(app.NewBalances(ledger), profile.DevRoutes(), Guards{}, slog.New(slog.NewJSONHandler(io.Discard, nil)))
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequestWithContext(context.Background(), http.MethodGet, target, nil))
	return recorder
}

// body decodes the whole body, so that a missing or an extra member fails a comparison.
func body(t *testing.T, r *httptest.ResponseRecorder) map[string]any {
	t.Helper()
	var decoded map[string]any
	if err := json.Unmarshal(r.Body.Bytes(), &decoded); err != nil {
		t.Fatalf("body %q: %v", r.Body, err)
	}
	return decoded
}

func TestBalanceWithAnAmountOfZero(t *testing.T) {
	ledger := &fakeLedger{account: domain.Account{
		ID: accountID, Type: "BANK_SAFEGUARDING", Balance: domain.Money{AmountMinor: 0, Currency: "SGD"},
	}}

	res := get(t, ledger, config.Local, path)

	if res.Code != http.StatusOK || res.Header().Get("Content-Type") != "application/json" {
		t.Fatalf("got %d %q", res.Code, res.Header().Get("Content-Type"))
	}
	want := map[string]any{
		"account_id": accountID,
		"type":       "BANK_SAFEGUARDING",
		"balance":    map[string]any{"amount": float64(0), "currency": "SGD"},
	}
	if got := body(t, res); !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v, want %v", got, want)
	}
}

func TestErrorsAreProblemBodies(t *testing.T) {
	cases := map[string]struct {
		err    error
		status int
		code   string
	}{
		"unknown account":    {app.ErrNotFound, 404, "NOT_FOUND"},
		"refused argument":   {app.ErrInvalidArgument, 400, "VALIDATION_FAILED"},
		"deadline":           {app.ErrDeadlineExceeded, 504, "DEADLINE_EXCEEDED"},
		"ledger unreachable": {app.ErrUnavailable, 503, "UNAVAILABLE"},
		"ledger overloaded":  {app.ErrOverloaded, 503, "OVERLOADED"},
		"anything else":      {errors.New("a secret detail"), 500, "INTERNAL"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			res := get(t, &fakeLedger{err: tc.err}, config.CI, path)

			if res.Code != tc.status {
				t.Fatalf("status %d, want %d", res.Code, tc.status)
			}
			if got := res.Header().Get("Content-Type"); got != "application/problem+json" {
				t.Errorf("Content-Type %q", got)
			}
			if got := res.Header().Get("Retry-After"); (got != "") != (tc.status == 503) {
				t.Errorf("Retry-After %q", got)
			}
			got := body(t, res)
			detail, _ := got["detail"].(string)
			if detail == "" {
				t.Error("no detail")
			}
			delete(got, "detail")
			want := map[string]any{
				"type": "about:blank", "title": http.StatusText(tc.status), "status": float64(tc.status),
				"instance": path, "code": tc.code, "trace_id": res.Header().Get("X-Trace-Id"),
			}
			if tc.code == "VALIDATION_FAILED" {
				want["errors"] = []any{map[string]any{"field": "accountId", "problem": "must be a UUID"}}
			}
			if !reflect.DeepEqual(got, want) {
				t.Errorf("got %v, want %v", got, want)
			}
		})
	}
}

func TestMalformedAccountIDIsRefusedWithoutCallingTheLedger(t *testing.T) {
	for _, id := range []string{
		"1", "not-a-uuid",
		"00000000000070008000000000000001",
		"%7B" + accountID + "%7D",
		"urn:uuid:" + accountID,
		"00000000-0000-7000-8000-00000000000g",
	} {
		ledger := &fakeLedger{}
		res := get(t, ledger, config.Local, "/dev/v1/accounts/"+id+"/balance")

		if res.Code != http.StatusBadRequest {
			t.Fatalf("%s: status %d", id, res.Code)
		}
		got := body(t, res)
		if got["code"] != "VALIDATION_FAILED" || got["errors"] == nil {
			t.Errorf("%s: got %v", id, got)
		}
		if len(ledger.asked) != 0 {
			t.Errorf("%s: the ledger was asked", id)
		}
	}
}

// Acceptance test 8.
func TestDevRouteDoesNotExistOutsideLocalAndCI(t *testing.T) {
	for _, profile := range []config.Profile{config.Kind, ""} {
		for _, target := range []string{path, "/dev/v1/accounts/not-a-uuid/balance"} {
			ledger := &fakeLedger{}
			res := get(t, ledger, profile, target)

			if res.Code != http.StatusNotFound || body(t, res)["code"] != "NOT_FOUND" {
				t.Errorf("profile %q, %s: %d %s", profile, target, res.Code, res.Body)
			}
			if len(ledger.asked) != 0 {
				t.Errorf("profile %q: the ledger was asked", profile)
			}
		}
	}
}

type panicking struct{}

func (panicking) Balance(context.Context, string) (domain.Account, error) { panic("boom") }

func TestAPanicAnswersInternal(t *testing.T) {
	res := get(t, panicking{}, config.Local, path)
	if res.Code != http.StatusInternalServerError || body(t, res)["code"] != "INTERNAL" {
		t.Fatalf("got %d %s", res.Code, res.Body)
	}
}

func TestOps(t *testing.T) {
	stopping := false
	ops := NewOps(func() bool { return stopping }, nil)
	status := func(target string) int {
		recorder := httptest.NewRecorder()
		ops.ServeHTTP(recorder, httptest.NewRequestWithContext(context.Background(), http.MethodGet, target, nil))
		return recorder.Code
	}

	if status("/livez") != 200 || status("/readyz") != 200 {
		t.Fatal("not live and ready")
	}
	stopping = true
	if status("/livez") != 200 || status("/readyz") != 503 {
		t.Fatal("a stopping instance is live and not ready")
	}
}

// Milestone 3a-1, slice 1. The contract fixes these routes and nothing serves them yet (oapi-codegen.yaml). Until then
// they are unknown paths: no stub answers for them.
func TestM3a1Slice1RoutesOfTheContractThatAreNotServedYetAreNotFound(t *testing.T) {
	handler := NewAPI(app.NewBalances(&fakeLedger{}), true, Guards{}, slog.New(slog.NewJSONHandler(io.Discard, nil)))
	for _, route := range []string{
		"POST /v1/sellers", "GET /v1/sellers", "GET /v1/sellers/" + accountID,
		"GET /v1/sellers/" + accountID + "/balances",
		"POST /v1/payments", "GET /v1/payments", "GET /v1/payments/" + accountID,
		"POST /v1/payments/" + accountID + "/release",
		"POST /bank/v1/credit-notifications",
	} {
		method, target, _ := strings.Cut(route, " ")
		res := httptest.NewRecorder()
		handler.ServeHTTP(res, httptest.NewRequestWithContext(context.Background(), method, target, nil))

		if res.Code != http.StatusNotFound || body(t, res)["code"] != "NOT_FOUND" {
			t.Errorf("%s: %d %s", route, res.Code, res.Body)
		}
	}
}

// Without the store there is no signature check to pass, and nothing behind it.
func TestSlice8WithoutGuardsTheSignedAreasAreUnknownPaths(t *testing.T) {
	handler := NewAPI(app.NewBalances(&fakeLedger{}), true, Guards{}, slog.New(slog.NewJSONHandler(io.Discard, nil)))
	for _, path := range []string{"/v1/sellers", "/bank/v1/credit-notifications"} {
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, httptest.NewRequestWithContext(context.Background(), http.MethodPost, path, nil))
		if w.Code != http.StatusNotFound {
			t.Errorf("%s: %d", path, w.Code)
		}
	}
}
