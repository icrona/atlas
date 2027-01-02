package httpadapter

import (
	"bytes"
	"context"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

// hangingUp is a ledger call during which the caller goes away.
type hangingUp struct{ hangUp context.CancelFunc }

func (h hangingUp) Balance(ctx context.Context, _ string) (domain.Account, error) {
	h.hangUp()
	<-ctx.Done()
	return domain.Account{}, fmt.Errorf("ledger: %w", ctx.Err())
}

func TestACallerThatHangsUpIsNotAnError(t *testing.T) {
	var logs bytes.Buffer
	logger := slog.New(slog.NewJSONHandler(&logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	handler := NewAPI(app.NewBalances(hangingUp{cancel}), true, Guards{}, logger)
	res := httptest.NewRecorder()

	handler.ServeHTTP(res, httptest.NewRequestWithContext(ctx, http.MethodGet, path, nil))

	if res.Code != 499 || res.Body.Len() != 0 {
		t.Errorf("got %d %q", res.Code, res.Body)
	}
	if got := logs.String(); !strings.Contains(got, `"level":"DEBUG"`) || strings.Contains(got, `"level":"ERROR"`) {
		t.Errorf("logs: %s", got)
	}
}
