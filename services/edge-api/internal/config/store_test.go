package config

import (
	"os"
	"reflect"
	"strings"
	"testing"
)

func TestSlice8TheStoreIsOffUntilADatabaseIsSet(t *testing.T) {
	key, written := newKey(t)
	off, err := Load(env(map[string]string{ProfileVar: "ci", LedgerAddrVar: "ledger:9090", TokenKeyVar: written}))
	if err != nil || off.Store != nil || !reflect.DeepEqual(off.TokenKey, key) {
		t.Fatalf("%+v, %v", off, err)
	}

	// With a store the token key comes from Secrets Manager, so the environment needs none.
	on, err := Load(env(map[string]string{
		ProfileVar: "ci", LedgerAddrVar: "ledger:9090", DBURLVar: "postgres://postgres:5432/edge", DBPasswordVar: "p",
	}))
	if err != nil {
		t.Fatal(err)
	}
	want := &Store{ //nolint:gosec // Names of secrets and a dummy password.
		URL: "postgres://postgres:5432/edge", User: "edge_app", Password: "p", PoolSize: 8,
		KMSKeyID: "alias/atlas-api-secrets", TokenSecretID: "atlas/edge-api/token-signing-key",
		BankSecretID: "atlas/bank/api-signing-secret",
	}
	if !reflect.DeepEqual(on.Store, want) || on.TokenKey != nil {
		t.Errorf("%+v", on.Store)
	}

	_, err = Load(env(map[string]string{
		ProfileVar: "ci", LedgerAddrVar: "ledger:9090", DBURLVar: "edge:hunter2@postgres", DBPoolSizeVar: "0",
	}))
	if err == nil || !strings.Contains(err.Error(), DBURLVar) || !strings.Contains(err.Error(), DBPoolSizeVar) ||
		strings.Contains(err.Error(), "hunter2") {
		t.Errorf("a wrong store: %v", err)
	}
}

func TestSlice8TheMigrationTakesTheMigratorsLogin(t *testing.T) {
	m, err := LoadMigration(env(map[string]string{
		DBURLVar: "postgres://postgres/edge", DBMigratorUserVar: "edge_migrator", DBMigratorPasswdVar: "p",
	}))
	if err != nil || m != (Migration{"postgres://postgres/edge", "edge_migrator", "p"}) {
		t.Errorf("%+v, %v", m, err)
	}
	if _, err := LoadMigration(env(nil)); err == nil || !strings.Contains(err.Error(), DBMigratorUserVar) {
		t.Errorf("%v", err)
	}
}

func TestSlice8DevelopmentSecretsAreRefusedOutsideLocalAndCI(t *testing.T) {
	dev := committed(t, "../../../../infra/compose/dev.env", `EDGE_API_TOKEN_PRIVATE_KEY=`)
	for _, profile := range []Profile{Local, CI} {
		if _, err := TokenKey(dev, profile); err != nil {
			t.Errorf("%s refuses the development key: %v", profile, err)
		}
		if _, err := BankSecret(devBankSecret, profile); err != nil {
			t.Errorf("%s refuses the development secret: %v", profile, err)
		}
	}
	for _, profile := range []Profile{Kind, "", "production"} {
		if _, err := TokenKey(dev, profile); err == nil || strings.Contains(err.Error(), dev) {
			t.Errorf("%q and the development key: %v", profile, err)
		}
		if _, err := BankSecret(devBankSecret, profile); err == nil || strings.Contains(err.Error(), devBankSecret) {
			t.Errorf("%q and the development secret: %v", profile, err)
		}
	}
	if _, err := BankSecret("", Local); err == nil {
		t.Error("an empty secret is accepted")
	}
	long := strings.Repeat("k", 32)
	if got, err := BankSecret(long, Kind); err != nil || string(got) != long {
		t.Errorf("%q, %v", got, err)
	}
	if _, err := BankSecret(long[1:], Kind); err == nil || strings.Contains(err.Error(), long[1:]) {
		t.Errorf("31 bytes: %v", err)
	}

	load := func(profile, password string) error {
		_, err := Load(env(map[string]string{
			ProfileVar: profile, LedgerAddrVar: "ledger:9090", DBURLVar: "postgres://postgres/edge", DBPasswordVar: password,
		}))
		return err
	}
	committedPassword := committed(t, "../../../../infra/compose/dev.env", `EDGE_DB_PASSWORD=`)
	for _, password := range []string{
		"", committedPassword, committed(t, "../../../../infra/compose/dev.env", `EDGE_DB_MIGRATOR_PASSWORD=`),
		committed(t, "../../../../infra/compose/dev.env", `EDGE_DB_CHECKER_PASSWORD=`),
	} {
		if err := load("kind", password); err == nil || !strings.Contains(err.Error(), DBPasswordVar) {
			t.Errorf("kind and the password %q: %v", password, err)
		}
		if err := load("ci", password); err != nil {
			t.Errorf("ci and the password %q: %v", password, err)
		}
	}
	if err := load("kind", "a-password-of-this-cluster"); err != nil {
		t.Errorf("another password: %v", err)
	}

	// Terraform puts the same two values into Secrets Manager, so the checks above are the ones that apply there.
	terraform, err := os.ReadFile("../../../../infra/terraform/edge.tf")
	if err != nil {
		t.Fatal(err)
	}
	for name, value := range map[string]string{"the token key": dev, "the bank's secret": devBankSecret} {
		if !strings.Contains(string(terraform), `"`+value+`"`) {
			t.Errorf("edge.tf does not hold %s of this service", name)
		}
	}
}

func committed(t *testing.T, file, prefix string) string {
	t.Helper()
	raw, err := os.ReadFile(file) //nolint:gosec // A file of the repository.
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range strings.Split(string(raw), "\n") {
		if value, ok := strings.CutPrefix(line, prefix); ok {
			return value
		}
	}
	t.Fatalf("no %s in %s", prefix, file)
	return ""
}

func TestSlice8ThePoolSizeIsBounded(t *testing.T) {
	load := func(size string) (Config, error) {
		return Load(env(map[string]string{
			ProfileVar: "ci", LedgerAddrVar: "ledger:9090", DBURLVar: "postgres://postgres/edge", DBPoolSizeVar: size,
		}))
	}
	for _, size := range []string{"0", "-1", "51", "2147483648", "4294967297", "many"} {
		if _, err := load(size); err == nil || !strings.Contains(err.Error(), DBPoolSizeVar) {
			t.Errorf("%s: %v", size, err)
		}
	}
	for size, want := range map[string]int32{"1": 1, "50": 50} {
		if got, err := load(size); err != nil || got.Store.PoolSize != want {
			t.Errorf("%s: %+v, %v", size, got.Store, err)
		}
	}
}
