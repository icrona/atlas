package main

import (
	"bytes"
	"context"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	httpadapter "github.com/icrona/atlas/services/edge-api/internal/adapter/http"
	"github.com/icrona/atlas/services/edge-api/internal/adapter/kms"
	"github.com/icrona/atlas/services/edge-api/internal/adapter/postgres"
	"github.com/icrona/atlas/services/edge-api/internal/app"
	"github.com/icrona/atlas/services/edge-api/internal/config"
	"github.com/icrona/atlas/services/edge-api/internal/domain"

	awsconfig "github.com/aws/aws-sdk-go-v2/config"
	awskms "github.com/aws/aws-sdk-go-v2/service/kms"
)

const (
	marketA    = "0190a000-0000-7000-8000-00000000000a"
	marketB    = "0190a000-0000-7000-8000-00000000000b"
	bankSecret = "dev-only-bank-api-secret" //nolint:gosec // The public development value.
)

// safeBuffer is a log that the service writes while the test reads.
type safeBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *safeBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *safeBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

// signedStack is edge-api with its store on: real PostgreSQL, and a fake of the two cloud services.
type signedStack struct {
	db    database
	aws   *fakeAWS
	api   string
	ops   string
	logs  *safeBuffer
	store *postgres.Store
	box   *kms.Envelope
}

func startSigned(t *testing.T, migrated bool) signedStack {
	t.Helper()
	der, err := x509.MarshalPKCS8PrivateKey(privateKey)
	if err != nil {
		t.Fatal(err)
	}
	s := signedStack{db: newDatabase(t, migrated), logs: &safeBuffer{}}
	s.aws = startAWS(t, map[string]string{
		"atlas/edge-api/token-signing-key": base64.StdEncoding.EncodeToString(der),
		"atlas/bank/api-signing-secret":    bankSecret,
	})
	cfg, err := config.Load(func(name string) string {
		return map[string]string{
			config.ProfileVar: "ci", config.LedgerAddrVar: "127.0.0.1:1",
			config.DBURLVar: dsn("", "", s.db.name), config.DBPasswordVar: appPassword,
		}[name]
	})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	apiListener, opsListener := listener(t), listener(t)
	done := make(chan error, 1)
	logger := slog.New(slog.NewJSONHandler(s.logs, &slog.HandlerOptions{Level: slog.LevelDebug}))
	go func() { done <- run(ctx, cfg, logger, apiListener, opsListener) }()
	t.Cleanup(func() {
		cancel()
		if err := <-done; err != nil {
			t.Error(err)
		}
	})
	s.api, s.ops = "http://"+apiListener.Addr().String(), "http://"+opsListener.Addr().String()

	// What the operator command of slice 10 will be wired with.
	s.store, err = postgres.Open(context.Background(), dsn("", "", s.db.name), "edge_app", appPassword, 8)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.store.Close)
	aws, err := awsconfig.LoadDefaultConfig(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	s.box = kms.New(awskms.NewFromConfig(aws), "alias/atlas-api-secrets")
	return s
}

// newKey gives a marketplace a key.
func (s signedStack) newKey(t *testing.T, marketplaceID, idempotencyKey string) app.CreatedAPIKey {
	t.Helper()
	key, err := app.NewCreateAPIKey(s.store, s.box).Do(context.Background(), app.CreateAPIKeyCommand{
		MarketplaceID: marketplaceID, IdempotencyKey: idempotencyKey, RequestHash: []byte("h"),
		Name: "server", CreatedBy: "operator",
	})
	if err != nil {
		t.Fatal(err)
	}
	return key
}

// call is a request as a marketplace or the bank sends it. The header may differ from what was signed.
type call struct {
	method, path, body string
	header             http.Header
}

func signedCall(key app.CreatedAPIKey, method, path, idempotencyKey, body string, at time.Time) call {
	header := http.Header{}
	header.Set("Atlas-Key-Id", key.ID)
	slot := ""
	if idempotencyKey != "" {
		header.Set("Idempotency-Key", idempotencyKey)
		slot = idempotencyKey
	}
	if method == http.MethodGet {
		slot = ""
	}
	header.Set("Atlas-Signature", domain.Sign([]byte(key.Secret), at, domain.SignedMessage{
		Method: method, PathWithQuery: path, Slot: slot, Body: []byte(body),
	}))
	return call{method: method, path: path, body: body, header: header}
}

type reply struct {
	status     int
	code       string
	retryAfter string
	// problem is the body without the trace id and the path, which differ between any two requests.
	problem string
}

func (c call) send(t *testing.T, base string) reply {
	t.Helper()
	request, err := http.NewRequestWithContext(context.Background(), c.method, base+c.path, strings.NewReader(c.body))
	if err != nil {
		t.Fatal(err)
	}
	request.Header = c.header.Clone()
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = response.Body.Close() }()
	raw, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	body := map[string]any{}
	if len(raw) > 0 {
		if err := json.Unmarshal(raw, &body); err != nil {
			t.Fatalf("%q: %v", raw, err)
		}
	}
	code, _ := body["code"].(string)
	delete(body, "trace_id")
	delete(body, "instance")
	rest, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	return reply{response.StatusCode, code, response.Header.Get("Retry-After"), string(rest)}
}

// No /v1 route is served yet, so a request that passes the check gets the answer of an unknown path.
const passed = "NOT_FOUND"

func TestSlice8_23_EveryFailureOfTheSignatureLooksTheSame(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")
	now := time.Now()
	post := func(at time.Time) call { return signedCall(key, "POST", "/v1/payments", "order-1", `{"a":1}`, at) }

	// The signature holds over the path with its query and the body exactly as sent.
	for _, good := range []call{
		post(now), post(now.Add(-4 * time.Minute)), post(now.Add(4 * time.Minute)),
		signedCall(key, "GET", "/v1/payments?state=HELD&seller_id=a%2Fb", "", "", now),
		signedCall(key, "GET", "/v1/payments", "ignored.on.a.get", "", now),
		signedCall(key, "POST", "/v1/payments/x/release", "", "", now),
		signedCall(key, "POST", "/v1/payments", "order-1", "{ \"a\" :\n 1 }", now),
	} {
		if got := good.send(t, s.api); got.status != http.StatusNotFound || got.code != passed {
			t.Errorf("%s %s with a good signature: %+v", good.method, good.path, got)
		}
	}

	unknown := app.CreatedAPIKey{APIKey: app.APIKey{ID: domain.NewKeyID()}, Secret: key.Secret}
	wrong := app.CreatedAPIKey{APIKey: key.APIKey, Secret: domain.NewSecret()}
	revoked := s.newKey(t, marketA, "k-2")
	exec(t, s.db.admin, "UPDATE api_keys SET state = 'REVOKED', revoked_at = now() WHERE key_id = $1", revoked.ID)
	with := func(c call, name string, values ...string) call {
		c.header = c.header.Clone()
		c.header.Del(name)
		for _, v := range values {
			c.header.Add(name, v)
		}
		return c
	}
	signature := post(now).header.Get("Atlas-Signature")

	var first *reply
	for name, bad := range map[string]call{
		"stale":            post(now.Add(-6 * time.Minute)),
		"future":           post(now.Add(6 * time.Minute)),
		"wrong signature":  signedCall(wrong, "POST", "/v1/payments", "order-1", `{"a":1}`, now),
		"unknown key":      signedCall(unknown, "POST", "/v1/payments", "order-1", `{"a":1}`, now),
		"revoked key":      signedCall(revoked, "POST", "/v1/payments", "order-1", `{"a":1}`, now),
		"no key id":        with(post(now), "Atlas-Key-Id"),
		"two key ids":      with(post(now), "Atlas-Key-Id", key.ID, key.ID),
		"the secret as id": with(post(now), "Atlas-Key-Id", key.Secret),
		"no signature":     with(post(now), "Atlas-Signature"),
		"two signatures":   with(post(now), "Atlas-Signature", signature, signature),
		"upper case":       with(post(now), "Atlas-Signature", strings.ToUpper(signature)),
	} {
		got := bad.send(t, s.api)
		if got.status != http.StatusUnauthorized || got.code != "INVALID_SIGNATURE" {
			t.Errorf("%s: %+v", name, got)
		}
		if first == nil {
			first = &got
		} else if got != *first {
			t.Errorf("%s answers differently: %+v and %+v", name, got, *first)
		}
	}

	for name, bad := range map[string]call{
		"dot":      signedCall(key, "POST", "/v1/payments", "order.1", `{}`, now),
		"too long": signedCall(key, "POST", "/v1/payments", strings.Repeat("a", 65), `{}`, now),
		"empty":    with(signedCall(key, "POST", "/v1/payments", "", `{}`, now), "Idempotency-Key", ""),
		"twice":    with(post(now), "Idempotency-Key", "order-1", "order-1"),
	} {
		got := bad.send(t, s.api)
		if got.status != http.StatusBadRequest || got.code != "VALIDATION_FAILED" ||
			!strings.Contains(got.problem, `"field":"Idempotency-Key"`) {
			t.Errorf("a %s key: %+v", name, got)
		}
	}

	large := signedCall(key, "POST", "/v1/payments", "order-1", strings.Repeat("a", 64<<10+1), now)
	if got := large.send(t, s.api); got.status != http.StatusRequestEntityTooLarge || got.code != "PAYLOAD_TOO_LARGE" {
		t.Errorf("a body over 64 KB: %+v", got)
	}
	full := signedCall(key, "POST", "/v1/payments", "order-1", strings.Repeat("a", 64<<10), now)
	if got := full.send(t, s.api); got.code != passed {
		t.Errorf("a body of 64 KB: %+v", got)
	}
	if query[bool](t, s.db.admin, "SELECT last_used_at IS NULL FROM api_keys WHERE key_id = $1", key.ID) {
		t.Error("last_used_at was not written")
	}

	// What is logged: why, and the key id. Never a secret, a signature, a body or an idempotency key.
	logs := s.logs.String()
	for _, want := range []string{"request refused", "unknown key", "revoked key", "outside the time window", key.ID} {
		if !strings.Contains(logs, want) {
			t.Errorf("the log has no %q", want)
		}
	}
	// An id that no row has is the caller's own text.
	for name, secret := range map[string]string{
		"an unknown key id": unknown.ID,
		"an API secret":     key.Secret, "a wrong secret": wrong.Secret, "a signature": signature[len(signature)-64:],
		"a body": `{"a":1}`, "an idempotency key": "order-1", "the bank's secret": bankSecret,
	} {
		if strings.Contains(logs, secret) {
			t.Errorf("the log holds %s", name)
		}
	}
}

// The route behind the check is the test's: it runs a command that keeps the key, as every command of /v1 will.
func TestSlice8_22_ACapturedRequestHasNoSecondEffectAndCannotBeChanged(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	s.db.marketplace(t, marketB, "ACTIVE")
	key, other := s.newKey(t, marketA, "k-1"), s.newKey(t, marketB, "k-1")
	logger := slog.New(slog.NewJSONHandler(io.Discard, nil))
	command := app.NewCreateAPIKey(s.store, s.box)
	guard := httpadapter.MarketplaceGuard(app.NewAuthenticator(s.store, s.box, time.Now, logger), logger)
	route := guard(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		caller, _ := httpadapter.CallerFrom(r.Context())
		body, _ := io.ReadAll(r.Body)
		if _, err := command.Do(r.Context(), app.CreateAPIKeyCommand{
			MarketplaceID: caller.MarketplaceID, IdempotencyKey: caller.IdempotencyKey, RequestHash: body,
			Name: "made by a request", CreatedBy: caller.KeyID,
		}); err != nil {
			t.Error(err)
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	base := serveHandler(t, route)
	made := func() int {
		return query[int](t, s.db.admin, "SELECT count(*) FROM api_keys WHERE name = 'made by a request'")
	}

	captured := signedCall(key, "POST", "/v1/sellers?a=1", "order-1", `{"n":1}`, time.Now())
	for range 3 {
		if got := captured.send(t, base); got.status != http.StatusNoContent {
			t.Fatalf("%+v", got)
		}
	}
	if n := made(); n != 1 {
		t.Fatalf("three sends made %d rows", n)
	}

	for name, change := range map[string]func(c *call){
		"body":                           func(c *call) { c.body = `{"n":2}` },
		"path":                           func(c *call) { c.path = "/v1/payments?a=1" },
		"query":                          func(c *call) { c.path = "/v1/sellers?a=2" },
		"method":                         func(c *call) { c.method = "PUT" },
		"key":                            func(c *call) { c.header.Set("Idempotency-Key", "order-2") },
		"no key":                         func(c *call) { c.header.Del("Idempotency-Key") },
		"API key of another marketplace": func(c *call) { c.header.Set("Atlas-Key-Id", other.ID) },
	} {
		changed := captured
		changed.header = captured.header.Clone()
		change(&changed)
		if got := changed.send(t, base); got.code != "INVALID_SIGNATURE" {
			t.Errorf("with another %s: %+v", name, got)
		}
	}
	if n := made(); n != 1 {
		t.Errorf("%d rows after the changed requests", n)
	}
}

func TestSlice8ASuspendedMarketplaceReadsAndDoesNotCommand(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")
	exec(t, s.db.admin, "UPDATE marketplaces SET state = 'SUSPENDED'")

	read := signedCall(key, "GET", "/v1/payments", "", "", time.Now())
	if got := read.send(t, s.api); got.code != passed {
		t.Errorf("a read: %+v", got)
	}
	command := signedCall(key, "POST", "/v1/payments", "order-1", "{}", time.Now())
	if got := command.send(t, s.api); got.status != http.StatusForbidden || got.code != "MARKETPLACE_SUSPENDED" {
		t.Errorf("a command: %+v", got)
	}
	// Somebody without the secret does not learn of the suspension.
	forged := signedCall(app.CreatedAPIKey{APIKey: key.APIKey, Secret: "x"}, "POST", "/v1/payments", "order-1", "{}",
		time.Now())
	if got := forged.send(t, s.api); got.code != "INVALID_SIGNATURE" {
		t.Errorf("a forged command: %+v", got)
	}
}

func TestSlice8TheBankSignsWithItsMessageIdInTheKeysPlace(t *testing.T) {
	s := startSigned(t, true)
	const path, body = "/bank/v1/credit-notifications", `{"bank_reference":"R-1"}`
	bank := func(secret, messageID string, at time.Time) call {
		header := http.Header{}
		header.Set("Bank-Message-Id", messageID)
		header.Set("Atlas-Signature", domain.Sign([]byte(secret), at,
			domain.SignedMessage{Method: "POST", PathWithQuery: path, Slot: messageID, Body: []byte(body)}))
		return call{method: "POST", path: path, body: body, header: header}
	}

	if got := bank(bankSecret, "msg-1", time.Now()).send(t, s.api); got.code != passed {
		t.Errorf("the bank's call: %+v", got)
	}
	for name, bad := range map[string]call{
		"wrong secret": bank("other", "msg-1", time.Now()),
		"stale":        bank(bankSecret, "msg-1", time.Now().Add(-6*time.Minute)),
	} {
		if got := bad.send(t, s.api); got.code != "INVALID_SIGNATURE" {
			t.Errorf("%s: %+v", name, got)
		}
	}
	if got := bank(bankSecret, "msg.1", time.Now()).send(t, s.api); got.code != "VALIDATION_FAILED" {
		t.Errorf("a message id with a dot: %+v", got)
	}
	replayed := bank(bankSecret, "msg-1", time.Now())
	replayed.header.Set("Bank-Message-Id", "msg-2")
	if got := replayed.send(t, s.api); got.code != "INVALID_SIGNATURE" {
		t.Errorf("another message id: %+v", got)
	}
	if strings.Contains(s.logs.String(), bankSecret) || strings.Contains(s.logs.String(), "bank_reference") {
		t.Error("the log holds the bank's secret or a body")
	}
}

func TestSlice8SecretsAreStoredEncryptedAndBoundToTheirKey(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	first, second := s.newKey(t, marketA, "k-1"), s.newKey(t, marketA, "k-2")

	row := query[string](t, s.db.admin, "SELECT row_to_json(k)::text FROM api_keys k WHERE key_id = $1", first.ID)
	stored := query[[]byte](t, s.db.admin, "SELECT secret_encrypted FROM api_keys WHERE key_id = $1", first.ID)
	if strings.Contains(row, first.Secret) || bytes.Contains(stored, []byte(first.Secret)) {
		t.Fatal("the row holds the secret")
	}
	// A ciphertext moved to another row does not open: the key id is its additional data.
	exec(t, s.db.admin, `UPDATE api_keys SET secret_encrypted = $1 WHERE key_id = $2`, stored, second.ID)
	moved := app.CreatedAPIKey{APIKey: second.APIKey, Secret: first.Secret}
	if got := signedCall(moved, "GET", "/v1/sellers", "", "", time.Now()).send(t, s.api); got.status != 500 {
		t.Errorf("a moved ciphertext: %+v", got)
	}
}

func TestSlice8CreatingAKeyIsIdempotentAndLimitedToFive(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	s.db.marketplace(t, marketB, "SUSPENDED")
	command := app.NewCreateAPIKey(s.store, s.box)
	create := func(marketplace, idempotencyKey, hash string) (app.CreatedAPIKey, error) {
		return command.Do(context.Background(), app.CreateAPIKeyCommand{
			MarketplaceID: marketplace, IdempotencyKey: idempotencyKey, RequestHash: []byte(hash),
			Name: "server", CreatedBy: "operator",
		})
	}

	first := s.newKey(t, marketA, "k-1")
	repeat, err := create(marketA, "k-1", "h")
	if err != nil || repeat.ID != first.ID || repeat.Secret != "" {
		t.Errorf("a repeat: %+v, %v", repeat.APIKey, err)
	}
	if query[bool](t, s.db.admin, "SELECT confirmed_at IS NULL FROM api_keys WHERE key_id = $1", first.ID) {
		t.Error("a repeat was answered without confirmed_at")
	}
	if _, err := create(marketA, "k-1", "another"); err == nil || !strings.Contains(err.Error(), "idempotency") {
		t.Errorf("another request under the same key: %v", err)
	}
	if _, err := create(marketB, "k-1", "h"); !errors.Is(err, app.ErrMarketplaceSuspended) {
		t.Errorf("a suspended marketplace: %v", err)
	}

	// Eight at once for the four places that are left: the lock on the marketplace decides.
	results := make(chan error, 8)
	for i := range 8 {
		go func() {
			_, err := create(marketA, "at-once-"+strconv.Itoa(i), "h")
			results <- err
		}()
	}
	limited := 0
	for range 8 {
		if err := <-results; errors.Is(err, app.ErrKeyLimit) {
			limited++
		} else if err != nil {
			t.Error(err)
		}
	}
	if n := query[int](t, s.db.admin, "SELECT count(*) FROM api_keys WHERE state = 'ACTIVE'"); n != 5 || limited != 4 {
		t.Errorf("%d active keys, %d refused", n, limited)
	}
}

func TestSlice8WithoutKMSOrTheDatabaseASignedRequestIsRefused(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")
	send := func() reply { return signedCall(key, "GET", "/v1/sellers", "", "", time.Now()).send(t, s.api) }

	s.aws.kmsDown.Store(true)
	if got := send(); got.status != 503 || got.code != "UNAVAILABLE" || got.retryAfter == "" {
		t.Errorf("with KMS down: %+v", got)
	}
	s.aws.kmsDown.Store(false)
	for range 2 {
		if got := send(); got.code != passed {
			t.Fatalf("with KMS back: %+v", got)
		}
	}
	// The secret is now in memory, for a minute.
	s.aws.kmsDown.Store(true)
	if got := send(); got.code != passed {
		t.Errorf("with KMS down and the secret in memory: %+v", got)
	}
	// A revocation does not wait for that minute.
	exec(t, s.db.admin, "UPDATE api_keys SET state = 'REVOKED'")
	if got := send(); got.code != "INVALID_SIGNATURE" {
		t.Errorf("a revoked key in memory: %+v", got)
	}

	// No new connection, and the ones there are end.
	super := connect(t, dsn("postgres", superuserPassword, "postgres"))
	exec(t, super, "ALTER DATABASE "+s.db.name+" ALLOW_CONNECTIONS false")
	exec(t, super, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'edge_app' AND datname = $1",
		s.db.name)
	if got := send(); got.status != 503 || got.code != "UNAVAILABLE" {
		t.Errorf("with the database away: %+v", got)
	}
	if got := getStatus(t, s.ops+"/readyz"); got != 503 {
		t.Errorf("ready with the database away: %d", got)
	}
}

func TestSlice8ReadinessAsksForTheSchemaAndTheRolesMayDoNoMore(t *testing.T) {
	s := startSigned(t, false)
	if got := getStatus(t, s.ops+"/readyz"); got != 503 {
		t.Errorf("ready before the migration: %d", got)
	}
	migration := map[string]string{
		config.DBURLVar: dsn("", "", s.db.name), config.DBMigratorUserVar: "edge_migrator",
		config.DBMigratorPasswdVar: migratorPassword,
	}
	for range 2 {
		if err := migrate(context.Background(), func(name string) string { return migration[name] }); err != nil {
			t.Fatal(err)
		}
	}
	if got := getStatus(t, s.ops+"/readyz"); got != 200 {
		t.Errorf("not ready after the migration: %d", got)
	}

	app := connect(t, dsn("edge_app", appPassword, s.db.name))
	checker := connect(t, dsn("edge_checker", checkerPassword, s.db.name))
	seeded := database{name: s.db.name, admin: s.db.admin}
	seeded.marketplace(t, marketA, "ACTIVE")
	seeded.marketplace(t, marketB, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")
	// Whose key it is cannot be rewritten: it would then sign for the other marketplace.
	for _, statement := range []string{
		"UPDATE api_keys SET marketplace_id = '" + marketB + "'", "UPDATE api_keys SET secret_encrypted = '\\x00'",
		"UPDATE api_keys SET key_id = 'x'", "UPDATE sellers SET marketplace_id = '" + marketB + "'",
		"UPDATE marketplaces SET id = gen_random_uuid()",
	} {
		if _, err := app.Exec(context.Background(), statement); err == nil {
			t.Errorf("the service may run %s", statement)
		}
	}
	exec(t, app, "UPDATE api_keys SET state = 'REVOKED', revoked_at = now(), confirmed_at = now() WHERE key_id = $1",
		key.ID)
	exec(t, app, "SELECT state FROM marketplaces WHERE id = $1 FOR UPDATE", marketA)
	for _, refused := range []struct {
		name, statement string
		do              func(string) error
	}{
		{"the service deletes", "DELETE FROM api_keys", execError(app)},
		{"the service changes the schema", "CREATE TABLE x (a int)", execError(app)},
		{"the checker reads a secret", "SELECT secret_encrypted FROM api_keys", execError(checker)},
		{"the checker writes", "DELETE FROM inbox", execError(checker)},
	} {
		if err := refused.do(refused.statement); err == nil {
			t.Errorf("%s", refused.name)
		}
	}
	exec(t, checker, "SELECT key_id, marketplace_id, state FROM api_keys")
}

// serveHandler serves a handler on a local port until the test ends.
func serveHandler(t *testing.T, handler http.Handler) string {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	return server.URL
}

// getStatus is the status of a GET on the operations port.
func getStatus(t *testing.T, url string) int {
	t.Helper()
	request, err := http.NewRequestWithContext(context.Background(), http.MethodGet, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	return response.StatusCode
}

func TestSlice8AStoreWithEveryConnectionTakenTurnsTheCallAway(t *testing.T) {
	db := newDatabase(t, true)
	db.marketplace(t, marketA, "ACTIVE")
	store, err := postgres.Open(context.Background(), dsn("", "", db.name), "edge_app", appPassword, 1)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(store.Close)
	held, release, done := make(chan struct{}), make(chan struct{}), make(chan error)
	go func() {
		done <- store.InKeyTransaction(context.Background(), func(app.KeyTransaction) error {
			close(held)
			<-release
			return nil
		})
	}()
	<-held
	if _, err := store.FindKey(context.Background(), domain.NewKeyID()); !errors.Is(err, app.ErrOverloaded) {
		t.Errorf("with the pool taken: %v", err)
	}
	close(release)
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if _, err := store.FindKey(context.Background(), domain.NewKeyID()); !errors.Is(err, app.ErrNotFound) {
		t.Errorf("with the pool free: %v", err)
	}
}

// rawStatus sends a request with no redirect followed, so that what the server answered is seen.
func (c call) rawStatus(t *testing.T, base string, body io.Reader) int {
	t.Helper()
	request, err := http.NewRequestWithContext(context.Background(), c.method, base+c.path, body)
	if err != nil {
		t.Fatal(err)
	}
	request.Header = c.header.Clone()
	client := http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	return response.StatusCode
}

// The target is signed as sent. Another spelling of the same resource is another string.
func TestSlice8_22_AnotherSpellingOfThePathOrQueryIsRefused(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")
	for signed, sent := range map[string][]string{
		"/v1/payments?a=1&b=2": {"/v1/payments?b=2&a=1", "/v1/payments?a=1&b=2&"},
		"/v1/payments?q=a+b":   {"/v1/payments?q=a%20b"},
		"/v1/payments?q=a%20b": {"/v1/payments?q=a+b"},
		"/v1/sellers":          {"/v1/sellers?", "/v1/sellers/", "/v1//sellers", "/v1/./sellers", "//v1/sellers"},
		"/v1/sellers/a%2Fb":    {"/v1/sellers/a/b", "/v1/sellers/a%2fb"},
	} {
		good := signedCall(key, "GET", signed, "", "", time.Now())
		if got := good.rawStatus(t, s.api, nil); got != http.StatusNotFound {
			t.Errorf("%s as signed: %d", signed, got)
		}
		for _, path := range sent {
			other := good
			other.path = path
			// A path the server cleans is answered with a redirect, which runs nothing. The signature does not fit the
			// new path either.
			if got := other.rawStatus(t, s.api, nil); got != http.StatusUnauthorized && (got < 300 || got > 399) {
				t.Errorf("signed %s, sent %s: %d", signed, path, got)
			}
		}
	}
}

func TestSlice8AChunkedBodyAHeadAndARepeatedMessageId(t *testing.T) {
	s := startSigned(t, true)
	s.db.marketplace(t, marketA, "ACTIVE")
	key := s.newKey(t, marketA, "k-1")

	// A reader of unknown length is sent in chunks, with no Content-Length to check first.
	chunked := func(body string) int {
		c := signedCall(key, "POST", "/v1/payments", "order-1", body, time.Now())
		return c.rawStatus(t, s.api, io.MultiReader(strings.NewReader(body)))
	}
	if got := chunked(`{"a":1}`); got != http.StatusNotFound {
		t.Errorf("a chunked body: %d", got)
	}
	if got := chunked(strings.Repeat("a", 64<<10+1)); got != http.StatusRequestEntityTooLarge {
		t.Errorf("a chunked body over 64 KB: %d", got)
	}
	head := signedCall(key, "HEAD", "/v1/sellers", "", "", time.Now())
	if got := head.rawStatus(t, s.api, nil); got != http.StatusNotFound {
		t.Errorf("a signed HEAD: %d", got)
	}
	head.header.Del("Atlas-Signature")
	if got := head.rawStatus(t, s.api, nil); got != http.StatusUnauthorized {
		t.Errorf("an unsigned HEAD: %d", got)
	}

	const path = "/bank/v1/credit-notifications"
	header := http.Header{}
	header.Add("Bank-Message-Id", "msg-1")
	header.Add("Bank-Message-Id", "msg-1")
	header.Set("Atlas-Signature", domain.Sign([]byte(bankSecret), time.Now(),
		domain.SignedMessage{Method: "POST", PathWithQuery: path, Slot: "msg-1", Body: []byte("{}")}))
	if got := (call{method: "POST", path: path, body: "{}", header: header}).send(t, s.api); got.code != "VALIDATION_FAILED" {
		t.Errorf("two message ids: %+v", got)
	}
}

// The probe has its own connection, a held row makes "unavailable", and last_used_at is written once a minute.
func TestSlice8TheStoreUnderALockAndWithEveryConnectionTaken(t *testing.T) {
	db := newDatabase(t, true)
	db.marketplace(t, marketA, "ACTIVE")
	ctx := context.Background()
	store, err := postgres.Open(ctx, dsn("", "", db.name), "edge_app", appPassword, 1)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(store.Close)

	held, release, done := make(chan struct{}), make(chan struct{}), make(chan error)
	go func() {
		done <- store.InKeyTransaction(ctx, func(app.KeyTransaction) error {
			close(held)
			<-release
			return nil
		})
	}()
	<-held
	probe, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	if err := store.Ready(probe); err != nil {
		t.Errorf("not ready with the pool taken: %v", err)
	}
	start := time.Now()
	if err := store.TouchKey(ctx, marketA, "k"); err != nil || time.Since(start) > 200*time.Millisecond {
		t.Errorf("a touch with the pool taken: %v after %s", err, time.Since(start))
	}
	close(release)
	if err := <-done; err != nil {
		t.Fatal(err)
	}

	exec(t, db.admin, `INSERT INTO api_keys (key_id, marketplace_id, idempotency_key, request_hash, name,
		secret_encrypted, state, created_by, last_used_at)
		VALUES ('k', $1, 'i', '\x01', 'n', '\x01', 'ACTIVE', 'o', now() - interval '30 seconds')`, marketA)
	age := func() float64 {
		return query[float64](t, db.admin, "SELECT extract(epoch FROM now() - last_used_at)::float8 FROM api_keys")
	}
	if err := store.TouchKey(ctx, marketA, "k"); err != nil || age() < 30 {
		t.Errorf("written again within a minute: %v, %v seconds old", err, age())
	}
	exec(t, db.admin, "UPDATE api_keys SET last_used_at = now() - interval '2 minutes'")
	if err := store.TouchKey(ctx, marketA, "k"); err != nil || age() > 30 {
		t.Errorf("not written after a minute: %v, %v seconds old", err, age())
	}

	// Another transaction holds the marketplace's row past lock_timeout.
	locked, err := db.admin.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = locked.Rollback(ctx) }()
	if _, err := locked.Exec(ctx, "SELECT 1 FROM marketplaces FOR UPDATE"); err != nil {
		t.Fatal(err)
	}
	err = store.InKeyTransaction(ctx, func(tx app.KeyTransaction) error {
		_, err := tx.LockMarketplace(ctx, marketA)
		return err
	})
	if !errors.Is(err, app.ErrUnavailable) {
		t.Errorf("a lock timeout: %v", err)
	}
}
