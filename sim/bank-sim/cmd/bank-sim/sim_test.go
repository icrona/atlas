package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/icrona/atlas/sim/bank-sim/internal/api"
	"github.com/icrona/atlas/sim/bank-sim/internal/delivery"
	"github.com/icrona/atlas/sim/bank-sim/internal/store"
)

const (
	secret  = "a-test-secret"
	path    = "/bank/v1/credit-notifications"
	account = "9900000000000010"
	sender  = "8811223344556677"
)

// clock is a clock that only the test moves.
type clock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *clock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *clock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

// call is one notification as the fake Atlas received it.
type call struct {
	messageID, body, traceparent string
	t                            int64
}

func (c call) reference(t *testing.T) string {
	t.Helper()
	var body struct {
		BankReference string `json:"bank_reference"`
	}
	if err := json.Unmarshal([]byte(c.body), &body); err != nil {
		t.Fatal(err)
	}
	return body.BankReference
}

// atlas is a fake edge-api. It checks each signature as the design describes it, not with the simulator's own code.
type atlas struct {
	t      *testing.T
	clock  *clock
	server *httptest.Server

	mu    sync.Mutex
	calls []call
	// answers are given in turn; the last one stays. 0 means no answer until the caller gives up.
	answers []int
}

func newAtlas(t *testing.T, c *clock, answers ...int) *atlas {
	a := &atlas{t: t, clock: c, answers: answers}
	a.server = httptest.NewServer(a)
	t.Cleanup(a.server.Close)
	return a
}

var header = regexp.MustCompile(`^t=([0-9]+),v1=([0-9a-f]{64})$`)

func (a *atlas) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	messageID := r.Header.Get("Bank-Message-Id")
	parts := header.FindStringSubmatch(r.Header.Get("Atlas-Signature"))
	if parts == nil || r.Method != http.MethodPost || r.URL.RequestURI() != path ||
		!regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`).MatchString(messageID) {
		a.t.Errorf("request: %s %s %v", r.Method, r.URL, r.Header)
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	at, _ := strconv.ParseInt(parts[1], 10, 64)
	hash := sha256.Sum256(body)
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = fmt.Fprintf(mac, "%s.POST.%s.%s.%s", parts[1], path, messageID, hex.EncodeToString(hash[:]))
	given, _ := hex.DecodeString(parts[2])
	if !hmac.Equal(given, mac.Sum(nil)) {
		a.t.Error("wrong signature")
	}
	if age := a.clock.Now().Unix() - at; age < -300 || age > 300 {
		a.t.Errorf("timestamp %d s from the clock", age)
	}

	a.mu.Lock()
	a.calls = append(a.calls, call{messageID, string(body), r.Header.Get("Traceparent"), at})
	status := http.StatusOK
	if len(a.answers) > 0 {
		status = a.answers[0]
		if len(a.answers) > 1 {
			a.answers = a.answers[1:]
		}
	}
	a.mu.Unlock()
	if status == 0 {
		<-r.Context().Done()
		return
	}
	if status >= 300 && status < 400 {
		w.Header().Set("Location", "/elsewhere")
	}
	w.WriteHeader(status)
}

func (a *atlas) received() []call {
	a.mu.Lock()
	defer a.mu.Unlock()
	return append([]call(nil), a.calls...)
}

// logs is a log sink that several goroutines write to.
type logs struct {
	mu     sync.Mutex
	buffer bytes.Buffer
}

func (l *logs) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buffer.Write(p)
}

func (l *logs) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.buffer.String()
}

// sim is the simulator without its loops: the test decides when it sends.
type sim struct {
	t      *testing.T
	clock  *clock
	atlas  *atlas
	logs   *logs
	path   string
	store  *store.Store
	worker *delivery.Worker
	api    http.Handler
}

func newSim(t *testing.T, answers ...int) *sim {
	c := &clock{now: time.Date(2027, 1, 2, 3, 4, 5, 0, time.UTC)}
	s := &sim{t: t, clock: c, atlas: newAtlas(t, c, answers...), logs: &logs{},
		path: filepath.Join(t.TempDir(), "bank.db")}
	s.start()
	t.Cleanup(func() { _ = s.store.Close() })
	return s
}

func (s *sim) start() {
	database, err := store.Open(s.path)
	if err != nil {
		s.t.Fatal(err)
	}
	logger := slog.New(slog.NewJSONHandler(s.logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	worker, err := delivery.New(delivery.Config{
		Store: database, URL: s.atlas.server.URL + path, Secret: secret, Logger: logger, Now: s.clock.Now,
		AttemptTimeout: 200 * time.Millisecond, Retries: 4, Poll: time.Millisecond,
	})
	if err != nil {
		s.t.Fatal(err)
	}
	s.store, s.worker = database, worker
	s.api = api.New(database, s.clock.Now, database.Ping, logger)
}

// send makes every attempt that is due now.
func (s *sim) send() {
	ctx := context.Background()
	for s.worker.SendFirst(ctx) {
	}
	s.worker.SendRetries(ctx)
}

func (s *sim) request(method, target, body string) (int, string) {
	recorder := httptest.NewRecorder()
	request := httptest.NewRequestWithContext(context.Background(), method, target, strings.NewReader(body))
	s.api.ServeHTTP(recorder, request)
	return recorder.Code, recorder.Body.String()
}

func transfer(extra string) string {
	return `{"virtual_account":"` + account + `","amount":{"amount":10000,"currency":"SGD"},"sender_account":"` +
		sender + `"` + extra + `}`
}

func (s *sim) transfer(extra string) store.Receipt {
	s.t.Helper()
	status, body := s.request(http.MethodPost, "/transfers", transfer(extra))
	var receipt store.Receipt
	if err := json.Unmarshal([]byte(body), &receipt); status != http.StatusCreated || err != nil {
		s.t.Fatalf("%d %s", status, body)
	}
	return receipt
}

func (s *sim) faults(body string) {
	s.t.Helper()
	if status, answer := s.request(http.MethodPut, "/faults", body); status != http.StatusOK {
		s.t.Fatalf("%d %s", status, answer)
	}
}

func (s *sim) expectCalls(want int) []call {
	s.t.Helper()
	calls := s.atlas.received()
	if len(calls) != want {
		s.t.Fatalf("%d notifications, want %d", len(calls), want)
	}
	return calls
}

func TestSlice11ATransferSendsOneSignedNotificationWithTheContractsBody(t *testing.T) {
	s := newSim(t)
	receipt := s.transfer(`,"bank_reference":"FT-1","value_at":"2027-01-02T10:00:00+08:00"`)

	s.send()
	s.clock.Advance(time.Hour)
	s.send()

	got := s.expectCalls(1)[0]
	want := `{"bank_reference":"FT-1","virtual_account":"` + account + `","amount":{"amount":10000,"currency":"SGD"},` +
		`"sender_account":"` + sender + `","value_at":"2027-01-02T02:00:00Z"}`
	if got.body != want {
		t.Errorf("body %s, want %s", got.body, want)
	}
	if receipt.BankReference != "FT-1" || receipt.MessageID != got.messageID {
		t.Errorf("receipt %+v, message %s", receipt, got.messageID)
	}
}

func TestSlice11ABankReferenceAndValueTimeAreGivenWhenAbsent(t *testing.T) {
	s := newSim(t)
	first, second := s.transfer(""), s.transfer("")

	s.send()

	allowed := regexp.MustCompile(`^[A-Za-z0-9-]{1,64}$`)
	if first.BankReference == second.BankReference || !allowed.MatchString(first.BankReference) {
		t.Errorf("references %s and %s", first.BankReference, second.BankReference)
	}
	calls := s.expectCalls(2)
	if calls[0].reference(t) != first.BankReference || !strings.Contains(calls[0].body, `"value_at":"2027-01-02T03:04:05Z"`) {
		t.Errorf("body %s", calls[0].body)
	}
}

func TestSlice11SendsAgainUntil2xxWithADoublingWait(t *testing.T) {
	s := newSim(t, 503, 404, 307, 500, 204)
	s.transfer("")
	s.send()

	for number, wait := range []time.Duration{time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second} {
		s.clock.Advance(wait - time.Millisecond)
		s.send()
		s.expectCalls(number + 1) // not yet due
		s.clock.Advance(time.Millisecond)
		s.send()
		s.expectCalls(number + 2)
	}
	s.clock.Advance(time.Hour)
	s.send()

	calls := s.expectCalls(5)
	for i, c := range calls[1:] {
		if c.messageID != calls[0].messageID || c.body != calls[0].body {
			t.Errorf("attempt %d is another message", i+2)
		}
		if c.t <= calls[i].t {
			t.Errorf("attempt %d reuses the timestamp", i+2)
		}
	}
}

func TestSlice11TheWaitStopsGrowingAtAMinute(t *testing.T) {
	for attempts, want := range map[int]time.Duration{1: time.Second, 2: 2 * time.Second, 6: 32 * time.Second,
		7: time.Minute, 8: time.Minute, 1000: time.Minute} {
		if got := delivery.Wait(attempts); got != want {
			t.Errorf("after %d attempts: %s, want %s", attempts, got, want)
		}
	}
}

func TestSlice11ALongOutageLogsOnlyWhileTheWaitGrows(t *testing.T) {
	s := newSim(t, 503)
	s.transfer("")
	for range 20 {
		s.send()
		s.clock.Advance(time.Minute)
	}
	s.expectCalls(20)
	if got := strings.Count(s.logs.String(), "notification not acknowledged"); got != 7 {
		t.Errorf("%d log lines, want 7", got)
	}
}

func TestSlice11ASilentReceiverIsGivenUpAndTriedAgain(t *testing.T) {
	s := newSim(t, 0, 200)
	s.transfer("")
	s.send()
	s.clock.Advance(time.Second)
	s.send()

	calls := s.expectCalls(2)
	if calls[0].messageID != calls[1].messageID {
		t.Error("another message id")
	}
}

func TestSlice11TheDuplicateFaultSendsTwoMessagesForOneBankReference(t *testing.T) {
	s := newSim(t)
	s.faults(`{"duplicate":true}`)
	receipt := s.transfer("")
	s.faults(`{}`)
	s.transfer("")

	s.send()

	calls := s.expectCalls(3)
	if calls[0].messageID == calls[1].messageID || calls[0].body != calls[1].body ||
		calls[0].reference(t) != receipt.BankReference || calls[1].reference(t) != receipt.BankReference {
		t.Errorf("not a duplicate: %+v", calls[:2])
	}
}

func TestSlice11TheDelayFaultHoldsNotificationsForItsTime(t *testing.T) {
	s := newSim(t)
	s.faults(`{"delay_seconds":30}`)
	s.transfer("")
	// Clearing the fault does not release what was created under it.
	s.faults(`{}`)

	s.clock.Advance(30*time.Second - time.Millisecond)
	s.send()
	s.expectCalls(0)
	s.clock.Advance(time.Millisecond)
	s.send()
	s.expectCalls(1)
}

func TestSlice11TheReverseOrderFaultReleasesNewestFirstWhenItIsCleared(t *testing.T) {
	s := newSim(t)
	s.faults(`{"reverse_order":true}`)
	first, second, third := s.transfer(""), s.transfer(""), s.transfer("")
	s.clock.Advance(time.Hour)
	s.send()
	s.expectCalls(0)

	s.faults(`{}`)
	fourth := s.transfer("")
	s.send()

	var got []string
	for _, c := range s.expectCalls(4) {
		got = append(got, c.messageID)
	}
	want := []string{third.MessageID, second.MessageID, first.MessageID, fourth.MessageID}
	if strings.Join(got, " ") != strings.Join(want, " ") {
		t.Errorf("order %v, want %v", got, want)
	}
}

func TestSlice11PendingNotificationsAndFaultsSurviveARestart(t *testing.T) {
	s := newSim(t, 503, 200)
	s.transfer("")
	s.send()
	s.faults(`{"delay_seconds":5}`)
	if err := s.store.Close(); err != nil {
		t.Fatal(err)
	}

	s.start()
	s.clock.Advance(time.Second)
	s.send()

	calls := s.expectCalls(2)
	if calls[0].messageID != calls[1].messageID {
		t.Error("another message id after the restart")
	}
	if status, body := s.request(http.MethodGet, "/faults", ""); status != http.StatusOK ||
		strings.TrimSpace(body) != `{"duplicate":false,"delay_seconds":5,"reverse_order":false}` {
		t.Errorf("%d %s", status, body)
	}
}

func TestSlice11ARepeatedTransferRequestIsOneTransfer(t *testing.T) {
	s := newSim(t)
	first := s.transfer(`,"bank_reference":"FT-7"`)
	if again := s.transfer(`,"bank_reference":"FT-7"`); again != first {
		t.Errorf("%+v, then %+v", first, again)
	}
	for _, other := range []string{
		strings.Replace(transfer(`,"bank_reference":"FT-7"`), "10000", "10001", 1),
		strings.Replace(transfer(`,"bank_reference":"FT-7"`), account, "9900123456789017", 1),
		transfer(`,"bank_reference":"FT-7","value_at":"2027-01-02T00:00:00Z"`),
	} {
		if status, body := s.request(http.MethodPost, "/transfers", other); status != http.StatusConflict {
			t.Errorf("%d %s", status, body)
		}
	}
	s.send()
	s.expectCalls(1)
}

func TestSlice11TheTestOnlyFlagRepeatsAKnownReferenceWithAnotherAmount(t *testing.T) {
	s := newSim(t)
	first := s.transfer(`,"bank_reference":"FT-9"`)
	other := strings.Replace(transfer(`,"bank_reference":"FT-9","test_only_repeat_reference":true`), "10000", "9999", 1)
	status, body := s.request(http.MethodPost, "/transfers", other)
	if status != http.StatusCreated || strings.Contains(body, first.MessageID) {
		t.Fatalf("%d %s", status, body)
	}
	// The reference still stands for the first transfer.
	if again := s.transfer(`,"bank_reference":"FT-9"`); again != first {
		t.Errorf("%+v, then %+v", first, again)
	}
	s.send()

	calls := s.expectCalls(2)
	if calls[0].reference(t) != "FT-9" || calls[1].reference(t) != "FT-9" || !strings.Contains(calls[1].body, "9999") {
		t.Errorf("%+v", calls)
	}
	unknown := transfer(`,"bank_reference":"FT-none","test_only_repeat_reference":true`)
	if status, body := s.request(http.MethodPost, "/transfers", unknown); status != http.StatusBadRequest {
		t.Errorf("unknown reference: %d %s", status, body)
	}
}

func TestSlice11InvalidRequestsStoreNothing(t *testing.T) {
	s := newSim(t)
	good := transfer("")
	replace := func(old, with string) string { return strings.Replace(good, old, with, 1) }
	for name, body := range map[string]string{
		"check digit":         replace(account, "9900000000000011"),
		"prefix":              replace(account, "9800000000000012"),
		"short account":       replace(account, "9900"),
		"reference with #":    transfer(`,"bank_reference":"a#b"`),
		"long reference":      transfer(`,"bank_reference":"` + strings.Repeat("a", 65) + `"`),
		"zero":                replace("10000", "0"),
		"negative":            replace("10000", "-1"),
		"fraction":            replace("10000", "1.5"),
		"too big for 64 bits": replace("10000", "9223372036854775808"),
		"unknown currency":    replace("SGD", "XXX"),
		"sender with letters": replace(sender, "12ab"),
		"value time":          transfer(`,"value_at":"yesterday"`),
		"unknown field":       transfer(`,"amont":1`),
		"flag alone":          transfer(`,"test_only_repeat_reference":true`),
		"two objects":         good + good,
		"not JSON":            "x",
	} {
		if status, answer := s.request(http.MethodPost, "/transfers", body); status != http.StatusBadRequest {
			t.Errorf("%s: %d %s", name, status, answer)
		}
	}
	for _, body := range []string{`{"delay_seconds":-1}`, `{"delay_seconds":3601}`, `{"drop":true}`} {
		if status, answer := s.request(http.MethodPut, "/faults", body); status != http.StatusBadRequest {
			t.Errorf("%s: %d %s", body, status, answer)
		}
	}
	s.send()
	s.expectCalls(0)
}

func TestSlice11NeitherTheSenderAccountNorTheSecretIsLogged(t *testing.T) {
	s := newSim(t, 503, 0, 200)
	s.faults(`{"duplicate":true}`)
	s.transfer(`,"bank_reference":"FT-2"`)
	s.request(http.MethodPost, "/transfers", strings.Replace(transfer(`,"bank_reference":"FT-2"`), "10000", "2", 1))
	s.request(http.MethodPost, "/transfers", transfer(`,"nonsense":1`))
	s.request(http.MethodPost, "/transfers", strings.Replace(transfer(""), `"`+sender+`"`, sender, 1))
	for range 3 {
		s.send()
		s.clock.Advance(time.Minute)
	}
	// A receiver that cannot be reached puts the URL and the cause into the error.
	s.atlas.server.Close()
	s.transfer("")
	s.send()

	written := s.logs.String()
	if !strings.Contains(written, "notification acknowledged") || !strings.Contains(written, "connection refused") {
		t.Fatalf("the log does not show the attempts:\n%s", written)
	}
	for _, forbidden := range []string{sender, secret, "v1="} {
		if strings.Contains(written, forbidden) {
			t.Errorf("the log holds %q:\n%s", forbidden, written)
		}
	}
}
