package load

import (
	"context"
	"crypto/sha256"
	"fmt"
	"sync"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

// The account types of the glossary that the recipes of the mix need.
const (
	sellerPending     = "SELLER_PENDING"
	sellerAvailable   = "SELLER_AVAILABLE"
	marketplaceFees   = "MARKETPLACE_FEES"
	payoutsInTransit  = "PAYOUTS_IN_TRANSIT"
	currency          = "SGD"
	bankSafeguardings = "00000000-0000-7000-8000-000000000001" // made by the ledger's first migration
)

// account is an account of this run and what the run itself has put into it and not taken out. An account keeps the
// money of earlier runs, so the real balance is at least this. The mix spends only this, so no normal entry can be
// refused for lack of money.
type account struct {
	id    string
	funds int64
}

type seller struct {
	id        string
	pending   account
	available account
}

type marketplace struct {
	id      string
	sellers []*seller
	fees    account
	transit account
}

// book is the accounts of the run.
type book struct {
	mu           sync.Mutex
	marketplaces []*marketplace
}

// take removes amount from the funds of the account, or says false.
func (b *book) take(a *account, amount int64) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if a.funds < amount {
		return false
	}
	a.funds -= amount
	return true
}

func (b *book) add(a *account, amount int64) {
	b.mu.Lock()
	defer b.mu.Unlock()
	a.funds += amount
}

// stableID is a UUID that depends on the name only, so that a second run asks for the same marketplaces and sellers.
func stableID(name string) string {
	sum := sha256.Sum256([]byte("atlas-loadgen:" + name))
	sum[6] = sum[6]&0x0f | 0x40
	sum[8] = sum[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", sum[0:4], sum[4:6], sum[6:8], sum[8:10], sum[10:16])
}

// openBook opens the accounts. The keys depend on the marketplace and seller only, so the ledger answers a second
// run with the accounts of the first.
func openBook(ctx context.Context, client *Client, marketplaces, sellers int) (*book, error) {
	b := &book{}
	open := func(key, marketplaceID, accountType, owner string) (account, error) {
		if err := ctx.Err(); err != nil {
			return account{}, err
		}
		id, _, err := client.openAccount(ctx, &ledgerv1.OpenAccountRequest{
			IdempotencyKey: key, MarketplaceId: marketplaceID, Type: accountType, OwnerRef: owner, Currency: currency,
		})
		if err != nil {
			return account{}, fmt.Errorf("open account %s: %w", key, err)
		}
		return account{id: id}, nil
	}
	for m := range marketplaces {
		market := &marketplace{id: stableID(fmt.Sprintf("marketplace:%d", m))}
		var err error
		if market.fees, err = open("loadgen:"+market.id+":"+marketplaceFees, market.id, marketplaceFees, market.id); err != nil {
			return nil, err
		}
		if market.transit, err = open("loadgen:"+market.id+":"+payoutsInTransit, market.id, payoutsInTransit, market.id); err != nil {
			return nil, err
		}
		for s := range sellers {
			one := &seller{id: stableID(fmt.Sprintf("seller:%d:%d", m, s))}
			if one.pending, err = open("seller:"+one.id+":"+sellerPending, market.id, sellerPending, one.id); err != nil {
				return nil, err
			}
			if one.available, err = open("seller:"+one.id+":"+sellerAvailable, market.id, sellerAvailable, one.id); err != nil {
				return nil, err
			}
			market.sellers = append(market.sellers, one)
		}
		b.marketplaces = append(b.marketplaces, market)
	}
	return b, nil
}
