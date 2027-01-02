package grpcadapter

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sync"
	"time"

	"google.golang.org/grpc/resolver"
)

// gRPC's own DNS resolver waits longer after each failed lookup, up to 2 minutes. After a long outage of the ledger,
// edge-api would go on answering 503 long after the ledger is back. This resolver looks the name up at a fixed pace.

const (
	scheme = "atlas-dns"
	// lookupInterval is the time from the start of one lookup to the start of the next.
	lookupInterval = 2 * time.Second
	// lookupTimeout bounds one lookup. It is shorter than a request's deadline, so a caller is told "unavailable".
	lookupTimeout = 2 * time.Second
	// minLookupGap is the least time between two lookups, however often gRPC asks.
	minLookupGap = 500 * time.Millisecond
)

// lookupFunc returns the addresses of a host, as net.Resolver.LookupHost does.
type lookupFunc func(ctx context.Context, host string) ([]string, error)

type resolverBuilder struct{ lookup lookupFunc }

func (resolverBuilder) Scheme() string { return scheme }

func (b resolverBuilder) Build(target resolver.Target, cc resolver.ClientConn, _ resolver.BuildOptions) (
	resolver.Resolver, error,
) {
	host, port, err := net.SplitHostPort(target.Endpoint())
	if err != nil {
		return nil, fmt.Errorf("ledger address %q: %w", target.Endpoint(), err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	r := &hostResolver{
		lookup: b.lookup, host: host, port: port, cc: cc,
		now: make(chan struct{}, 1), cancel: cancel,
	}
	r.done.Add(1)
	go r.watch(ctx)
	return r, nil
}

// hostResolver keeps the addresses of one host up to date.
type hostResolver struct {
	lookup     lookupFunc
	host, port string
	cc         resolver.ClientConn
	// now holds at most one request to look up before the interval is over.
	now    chan struct{}
	cancel context.CancelFunc
	done   sync.WaitGroup
}

// ResolveNow asks for a lookup without waiting for the interval. gRPC calls it when a connection fails.
func (r *hostResolver) ResolveNow(resolver.ResolveNowOptions) {
	select {
	case r.now <- struct{}{}:
	default: // One is already asked for.
	}
}

// Close stops the lookups and waits until the last one has returned.
func (r *hostResolver) Close() {
	r.cancel()
	r.done.Wait()
}

func (r *hostResolver) watch(ctx context.Context) {
	defer r.done.Done()
	// Until one lookup succeeds there is no list to keep, and gRPC has to be told why it has none.
	found := false
	for {
		started := time.Now()
		addresses, err := r.resolve(ctx)
		switch {
		case ctx.Err() != nil:
			return
		case err == nil:
			// A refused list is tried again at the next lookup.
			_ = r.cc.UpdateState(resolver.State{Addresses: addresses})
			found = true
		case !found:
			// Calls fail at once as unavailable, instead of waiting for their deadline.
			r.cc.ReportError(err)
		}
		// Otherwise the last good list stays.

		if !r.wait(ctx, started) {
			return
		}
	}
}

// wait returns when the next lookup is due, and false when the resolver is closed.
func (r *hostResolver) wait(ctx context.Context, started time.Time) bool {
	interval := time.NewTimer(time.Until(started.Add(lookupInterval)))
	defer interval.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-interval.C:
		return true
	case <-r.now:
	}
	select {
	case <-ctx.Done():
		return false
	case <-time.After(time.Until(started.Add(minLookupGap))):
		return true
	}
}

func (r *hostResolver) resolve(ctx context.Context) ([]resolver.Address, error) {
	ctx, cancel := context.WithTimeout(ctx, lookupTimeout)
	defer cancel()
	ips, err := r.lookup(ctx, r.host)
	if err == nil && len(ips) == 0 {
		err = errors.New("no addresses")
	}
	if err != nil {
		return nil, fmt.Errorf("looking up %q: %w", r.host, err)
	}
	addresses := make([]resolver.Address, 0, len(ips))
	for _, ip := range ips {
		addresses = append(addresses, resolver.Address{Addr: net.JoinHostPort(ip, r.port)})
	}
	return addresses, nil
}
