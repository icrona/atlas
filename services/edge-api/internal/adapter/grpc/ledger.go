// Package grpcadapter is the gRPC client of the ledger.
package grpcadapter

import (
	"context"
	"errors"
	"fmt"
	"net"
	"time"

	"go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
	"google.golang.org/grpc"
	"google.golang.org/grpc/backoff"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"

	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/domain"
	ledgerv1 "github.com/icrona/atlas/services/edge-api/internal/gen/atlas/ledger/v1"
)

// Ledger calls the ledger service. It implements app.Ledger.
type Ledger struct {
	conn   *grpc.ClientConn
	client ledgerv1.LedgerServiceClient
}

// Dial prepares the connection. It does not wait for the ledger: edge-api can start before it.
func Dial(addr string) (*Ledger, error) {
	return dial(addr, net.DefaultResolver.LookupHost)
}

func dial(addr string, lookup lookupFunc) (*Ledger, error) {
	// A ledger that comes back is found within a few seconds, not after gRPC's default of up to 2 minutes: this caps
	// the wait between connection attempts, and the resolver (resolver.go) does the same for the name lookup.
	reconnect := backoff.DefaultConfig
	reconnect.BaseDelay = 200 * time.Millisecond
	reconnect.MaxDelay = 2 * time.Second

	conn, err := grpc.NewClient(scheme+":///"+addr,
		grpc.WithResolvers(resolverBuilder{lookup: lookup}),
		// Plaintext inside the network. Internal tokens arrive in milestone 2.
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		// A client span for each call, and the trace context in its metadata, so that the ledger continues the trace.
		grpc.WithStatsHandler(otelgrpc.NewClientHandler()),
		grpc.WithConnectParams(grpc.ConnectParams{Backoff: reconnect, MinConnectTimeout: 2 * time.Second}),
		// One connection stays open, so calls are spread over the instances by the client.
		grpc.WithDefaultServiceConfig(`{"loadBalancingConfig":[{"round_robin":{}}]}`),
	)
	if err != nil {
		return nil, fmt.Errorf("ledger client for %q: %w", addr, err)
	}
	return &Ledger{conn: conn, client: ledgerv1.NewLedgerServiceClient(conn)}, nil
}

// Close closes the connection.
func (l *Ledger) Close() error {
	return l.conn.Close()
}

// Balance asks the ledger for one account.
func (l *Ledger) Balance(ctx context.Context, accountID string) (domain.Account, error) {
	res, err := l.client.GetBalance(ctx, &ledgerv1.GetBalanceRequest{AccountId: accountID})
	if err != nil {
		return domain.Account{}, translate(err)
	}
	// A missing balance must not read as a balance of zero.
	if res.GetBalance() == nil {
		return domain.Account{}, errors.New("ledger: the answer has no balance")
	}
	return domain.Account{
		ID:   res.GetAccountId(),
		Type: res.GetType(),
		Balance: domain.Money{
			AmountMinor: res.GetBalance().GetAmountMinor(),
			Currency:    res.GetBalance().GetCurrency(),
		},
	}, nil
}

// translate turns a gRPC status into the errors of the port. The status stays in the text, for the log.
func translate(err error) error {
	var kind error
	switch status.Code(err) {
	case codes.NotFound:
		kind = app.ErrNotFound
	case codes.InvalidArgument:
		kind = app.ErrInvalidArgument
	case codes.Unavailable:
		kind = app.ErrUnavailable
	case codes.DeadlineExceeded:
		kind = app.ErrDeadlineExceeded
	default:
		return fmt.Errorf("ledger: %w", err)
	}
	return fmt.Errorf("ledger: %w: %w", kind, err)
}
