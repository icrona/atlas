package app

import (
	"context"
	"testing"
	"time"

	"github.com/icrona/atlas/services/edge-api/internal/domain"
)

type deadlineRecorder struct{ left time.Duration }

func (d *deadlineRecorder) Balance(ctx context.Context, _ string) (domain.Account, error) {
	if deadline, ok := ctx.Deadline(); ok {
		d.left = time.Until(deadline)
	}
	return domain.Account{}, nil
}

func TestTheCallToTheLedgerHasADeadlineOfThreeSeconds(t *testing.T) {
	ledger := &deadlineRecorder{}
	if _, err := NewBalances(ledger).Get(context.Background(), "id"); err != nil {
		t.Fatal(err)
	}
	if ledger.left <= 2*time.Second || ledger.left > 3*time.Second {
		t.Fatalf("time left: %v", ledger.left)
	}
}
