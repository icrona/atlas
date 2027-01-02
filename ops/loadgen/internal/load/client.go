package load

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"math/rand/v2"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

// maxJitter bounds the random wait before a retry, as the services do (architecture, section 7.3).
const maxJitter = 100 * time.Millisecond

// Client calls the ledger. Each attempt has a deadline and a token of its own.
type Client struct {
	rpc      ledgerv1.LedgerServiceClient
	key      ed25519.PrivateKey
	deadline time.Duration
	retries  int
}

// Dial prepares a connection to the ledger. It does not wait for it. The caller closes the connection.
func Dial(addr string) (*grpc.ClientConn, error) {
	conn, err := grpc.NewClient("dns:///"+addr,
		// Plaintext inside the network. Who calls is proved by the token.
		grpc.WithTransportCredentials(insecure.NewCredentials()),
		grpc.WithDefaultServiceConfig(`{"loadBalancingConfig":[{"round_robin":{}}]}`),
	)
	if err != nil {
		return nil, fmt.Errorf("ledger client for %q: %w", addr, err)
	}
	return conn, nil
}

// NewClient makes a client that retries at most retries times.
func NewClient(conn grpc.ClientConnInterface, key ed25519.PrivateKey, deadline time.Duration, retries int) *Client {
	return &Client{rpc: ledgerv1.NewLedgerServiceClient(conn), key: key, deadline: deadline, retries: retries}
}

// call runs one attempt, and again only on "unavailable": the one status the design retries (architecture, section
// 7.3). The request is the same each time, its idempotency key included. It says how often it tried again.
//
// The context of an attempt does not come from ctx: stopping the run must not cut a posting in half, so a call in
// flight ends by its own deadline. ctx only stops further attempts.
func call[T any](ctx context.Context, c *Client, marketplaceID string,
	attempt func(context.Context) (T, error),
) (answer T, retried int, err error) {
	for {
		answer, err = func() (T, error) {
			token, err := signToken(c.key, marketplaceID, time.Now())
			if err != nil {
				var none T
				return none, err
			}
			attemptCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), c.deadline)
			defer cancel()
			return attempt(metadata.AppendToOutgoingContext(attemptCtx, "authorization", "Bearer "+token))
		}()
		if status.Code(err) != codes.Unavailable || retried >= c.retries {
			return answer, retried, err
		}
		select {
		case <-ctx.Done():
			return answer, retried, err
		case <-time.After(rand.N(maxJitter)): //nolint:gosec // Spreads retries out; nothing secret depends on it.
		}
		retried++
	}
}

func (c *Client) openAccount(ctx context.Context, req *ledgerv1.OpenAccountRequest) (string, int, error) {
	answer, retried, err := call(ctx, c, req.GetMarketplaceId(),
		func(ctx context.Context) (*ledgerv1.OpenAccountResponse, error) { return c.rpc.OpenAccount(ctx, req) })
	return answer.GetAccountId(), retried, err
}

func (c *Client) postEntry(ctx context.Context, req *ledgerv1.PostEntryRequest) (
	*ledgerv1.PostEntryResponse, int, error,
) {
	return call(ctx, c, req.GetMarketplaceId(),
		func(ctx context.Context) (*ledgerv1.PostEntryResponse, error) { return c.rpc.PostEntry(ctx, req) })
}
