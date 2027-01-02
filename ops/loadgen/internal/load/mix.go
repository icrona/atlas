package load

import (
	"fmt"
	"math/rand/v2"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

// Amounts in minor units.
const (
	payinAmount = 10_000
	feeAmount   = 300
	// A release or a reservation is small beside the seed, so a run of ordinary length does not run out of money.
	moveAmount = 1_000
	seedAmount = 100_000_000
	// More than any account here can hold, so the refusal is certain whatever earlier runs left.
	overdraftAmount = 1_000_000_000_000_000
)

// operation is one entry to post and what it does to the funds of the run. The sources are taken before the call and
// the targets added after an answer with an entry: an unknown outcome then leaves the funds too low, never too high.
type operation struct {
	req *ledgerv1.PostEntryRequest
	// hot says that the entry touches BANK_SAFEGUARDING.
	hot bool
	// overdraft says that the ledger must refuse it.
	overdraft bool
	targets   []target
}

type target struct {
	account *account
	amount  int64
}

// mix makes the operations of one client. It is not safe for use by two clients.
type mix struct {
	book     *book
	rng      *rand.Rand
	prefix   string // unique for this run and client, so that every key and bank reference is new
	sequence int
	hotShare float64
}

func (m *mix) next() string {
	m.sequence++
	return fmt.Sprintf("%s-%d", m.prefix, m.sequence)
}

func (m *mix) pick() (*marketplace, *seller) {
	market := m.book.marketplaces[m.rng.IntN(len(m.book.marketplaces))]
	return market, market.sellers[m.rng.IntN(len(market.sellers))]
}

// normal is an entry that must be accepted. A share of hotShare touches the bank account: a pay-in, or the settlement
// of a payout when one is reserved. The rest stay inside the ledger: releases and payout reservations.
func (m *mix) normal() operation {
	market, one := m.pick()
	if m.rng.Float64() < m.hotShare {
		// Half of the bank entries settle a reserved payout, when internal entries are part of the mix at all.
		if m.hotShare < 1 && m.rng.IntN(2) == 0 && m.book.take(&market.transit, moveAmount) {
			return m.settle(market)
		}
		return m.payin(market, one, payinAmount)
	}
	release := m.rng.IntN(2) == 0
	if release && m.book.take(&one.pending, moveAmount) {
		return m.release(market, one, moveAmount, feeAmount*moveAmount/payinAmount)
	}
	if m.book.take(&one.available, moveAmount) {
		return m.reserve(market, one, moveAmount)
	}
	if m.book.take(&one.pending, moveAmount) {
		return m.release(market, one, moveAmount, feeAmount*moveAmount/payinAmount)
	}
	// Nothing to move yet.
	return m.payin(market, one, payinAmount)
}

// overdraft is a payout reservation that no seller can afford.
func (m *mix) overdraft() operation {
	market, one := m.pick()
	op := m.reserve(market, one, overdraftAmount)
	op.overdraft, op.targets = true, nil
	return op
}

func (m *mix) payin(market *marketplace, one *seller, amount int64) operation {
	bankReference := m.next()
	req := entry("payin", bankReference, market.id, debit(bankSafeguardings, amount), credit(one.pending.id, amount))
	req.BankReference = bankReference
	return operation{req: req, hot: true, targets: []target{{&one.pending, amount}}}
}

func (m *mix) release(market *marketplace, one *seller, amount, fee int64) operation {
	// The key of a release ends with the payment's release attempt.
	req := entry("release", m.next()+":1", market.id,
		debit(one.pending.id, amount), credit(one.available.id, amount-fee), credit(market.fees.id, fee))
	return operation{req: req, targets: []target{{&one.available, amount - fee}, {&market.fees, fee}}}
}

func (m *mix) reserve(market *marketplace, one *seller, amount int64) operation {
	req := entry("payout-reserve", m.next(), market.id,
		debit(one.available.id, amount), credit(market.transit.id, amount))
	return operation{req: req, targets: []target{{&market.transit, amount}}}
}

// settle takes money that the caller has already removed from the marketplace's payouts in transit.
func (m *mix) settle(market *marketplace) operation {
	reference := m.next()
	req := entry("payout-settle", reference, market.id,
		debit(market.transit.id, moveAmount), credit(bankSafeguardings, moveAmount))
	req.BankReference = reference
	return operation{req: req, hot: true}
}

// entry builds a request. The key is the kind, a colon and the reference.
func entry(kind, reference, marketplaceID string, postings ...*ledgerv1.Posting) *ledgerv1.PostEntryRequest {
	return &ledgerv1.PostEntryRequest{
		IdempotencyKey: kind + ":" + reference,
		MarketplaceId:  marketplaceID,
		Kind:           kind,
		Reference:      reference,
		Actor:          tokenSubject,
		Postings:       postings,
	}
}

func debit(accountID string, amount int64) *ledgerv1.Posting {
	return posting(accountID, ledgerv1.Side_SIDE_DEBIT, amount)
}

func credit(accountID string, amount int64) *ledgerv1.Posting {
	return posting(accountID, ledgerv1.Side_SIDE_CREDIT, amount)
}

func posting(accountID string, side ledgerv1.Side, amount int64) *ledgerv1.Posting {
	return &ledgerv1.Posting{
		AccountId: accountID, Side: side, Amount: &ledgerv1.Money{AmountMinor: amount, Currency: currency},
	}
}
