package load

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/proto"

	ledgerv1 "github.com/icrona/atlas/ops/loadgen/internal/gen/atlas/ledger/v1"
)

var testPublic, testKey, _ = ed25519.GenerateKey(nil)

// call is what the fake saw of one attempt to post.
type seen struct {
	req    *ledgerv1.PostEntryRequest
	claims claims
	token  string
}

type fakeAccount struct {
	accountType, marketplace string
	balance                  int64
}

// fake is a ledger in memory: idempotent keys, balances that may not go below zero, and a token on every call.
type fake struct {
	ledgerv1.UnimplementedLedgerServiceServer

	mu       sync.Mutex
	accounts map[string]*fakeAccount
	opened   map[string]string // key -> account id
	opens    []seen
	answers  map[string]answered
	posts    []seen

	// before can fail an attempt. n counts the attempts to post, from 1.
	before func(n int, req *ledgerv1.PostEntryRequest) error
	// tamper can change an answer. repeat says that the key had an answer already.
	tamper func(repeat bool, answer *ledgerv1.PostEntryResponse)
}

func newFake() *fake {
	return &fake{
		accounts: map[string]*fakeAccount{bankSafeguardings: {accountType: "BANK_SAFEGUARDING"}},
		opened:   map[string]string{},
		answers:  map[string]answered{},
	}
}

// serve starts the fake and returns a client of it.
func serve(t *testing.T, f *fake, retries int) *Client {
	t.Helper()
	listener, err := (&net.ListenConfig{}).Listen(context.Background(), "tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	server := grpc.NewServer()
	ledgerv1.RegisterLedgerServiceServer(server, f)
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(server.Stop)
	conn, err := Dial(listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return NewClient(conn, testKey, 2*time.Second, retries)
}

func identify(ctx context.Context) (claims, string, error) {
	values := metadata.ValueFromIncomingContext(ctx, "authorization")
	if len(values) != 1 {
		return claims{}, "", status.Error(codes.Unauthenticated, "no token")
	}
	token := strings.TrimPrefix(values[0], "Bearer ")
	parts := strings.Split(token, ".")
	var c claims
	if len(parts) != 3 {
		return c, "", status.Error(codes.Unauthenticated, "not a token")
	}
	signature, err1 := base64.RawURLEncoding.DecodeString(parts[2])
	payload, err2 := base64.RawURLEncoding.DecodeString(parts[1])
	if err1 != nil || err2 != nil || !ed25519.Verify(testPublic, []byte(parts[0]+"."+parts[1]), signature) ||
		json.Unmarshal(payload, &c) != nil {
		return c, "", status.Error(codes.Unauthenticated, "bad token")
	}
	return c, token, nil
}

func (f *fake) OpenAccount(ctx context.Context, req *ledgerv1.OpenAccountRequest) (
	*ledgerv1.OpenAccountResponse, error,
) {
	c, token, err := identify(ctx)
	if err != nil {
		return nil, err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.opens = append(f.opens, seen{claims: c, token: token})
	if c.MarketplaceID != req.GetMarketplaceId() {
		return nil, status.Error(codes.PermissionDenied, "another marketplace")
	}
	id, ok := f.opened[req.GetIdempotencyKey()]
	if !ok {
		id = stableID("account:" + req.GetIdempotencyKey())
		f.opened[req.GetIdempotencyKey()] = id
		f.accounts[id] = &fakeAccount{accountType: req.GetType(), marketplace: req.GetMarketplaceId()}
	}
	return &ledgerv1.OpenAccountResponse{AccountId: id}, nil
}

func (f *fake) PostEntry(ctx context.Context, req *ledgerv1.PostEntryRequest) (*ledgerv1.PostEntryResponse, error) {
	c, token, err := identify(ctx)
	if err != nil {
		return nil, err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	f.posts = append(f.posts, seen{req: req, claims: c, token: token})
	if f.before != nil {
		if err := f.before(len(f.posts), req); err != nil {
			return nil, err
		}
	}
	first, repeat := f.answers[req.GetIdempotencyKey()]
	if repeat {
		if !proto.Equal(first.req, req) {
			return nil, status.Error(codes.AlreadyExists, "the key was used for another request")
		}
	} else {
		answer, err := f.apply(req)
		if err != nil {
			return nil, err
		}
		first = answered{req, answer}
		f.answers[req.GetIdempotencyKey()] = first
	}
	answer := proto.Clone(first.answer).(*ledgerv1.PostEntryResponse)
	if f.tamper != nil {
		f.tamper(repeat, answer)
	}
	return answer, nil
}

// apply posts the entry or refuses it, and checks what the real ledger would refuse as a mistake of the tool.
func (f *fake) apply(req *ledgerv1.PostEntryRequest) (*ledgerv1.PostEntryResponse, error) {
	invalid := func(why string) error { return status.Error(codes.InvalidArgument, why) }
	var debits, credits int64
	change := map[string]int64{}
	bank := false
	for _, p := range req.GetPostings() {
		a := f.accounts[p.GetAccountId()]
		if a == nil {
			return nil, status.Error(codes.NotFound, "unknown account")
		}
		if a.marketplace != "" && a.marketplace != req.GetMarketplaceId() {
			return nil, status.Error(codes.PermissionDenied, "another marketplace")
		}
		amount := p.GetAmount().GetAmountMinor()
		if amount <= 0 {
			return nil, invalid("amount")
		}
		debitNormal := a.accountType == "BANK_SAFEGUARDING"
		bank = bank || debitNormal
		if p.GetSide() == ledgerv1.Side_SIDE_DEBIT {
			debits += amount
		} else {
			credits += amount
		}
		if (p.GetSide() == ledgerv1.Side_SIDE_DEBIT) != debitNormal {
			amount = -amount
		}
		change[p.GetAccountId()] += amount
	}
	if debits != credits || len(req.GetPostings()) < 2 {
		return nil, invalid("does not balance")
	}
	if bank != (req.GetBankReference() != "") {
		return nil, invalid("bank reference")
	}
	if !strings.HasPrefix(req.GetIdempotencyKey(), req.GetKind()+":") {
		return nil, invalid("key")
	}
	for id, delta := range change {
		if a := f.accounts[id]; a.accountType != "BANK_SAFEGUARDING" && a.balance+delta < 0 {
			return &ledgerv1.PostEntryResponse{Answer: &ledgerv1.PostEntryResponse_Refusal{Refusal: &ledgerv1.Refusal{
				Reason: ledgerv1.RefusalReason_REFUSAL_REASON_INSUFFICIENT_FUNDS,
			}}}, nil
		}
	}
	for id, delta := range change {
		f.accounts[id].balance += delta
	}
	return &ledgerv1.PostEntryResponse{Answer: &ledgerv1.PostEntryResponse_Entry{Entry: &ledgerv1.Entry{
		Id: fmt.Sprintf("entry-%d", len(f.answers)+1), IdempotencyKey: req.GetIdempotencyKey(),
		MarketplaceId: req.GetMarketplaceId(), Kind: req.GetKind(), Reference: req.GetReference(),
		BankReference: req.GetBankReference(), Postings: req.GetPostings(),
	}}}, nil
}
