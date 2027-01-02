// Package config reads the configuration of edge-api from the environment.
package config

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
)

// Profile names the environment the service runs in.
type Profile string

// The environments of the design.
const (
	Local Profile = "local"
	CI    Profile = "ci"
	Kind  Profile = "kind"
)

// DevRoutes says whether the development routes exist. It names the profiles that have them, so that a new
// profile does not get them by accident.
func (p Profile) DevRoutes() bool {
	return p == Local || p == CI
}

// The environment variables.
const (
	ProfileVar    = "ATLAS_PROFILE"
	HTTPAddrVar   = "EDGE_API_HTTP_ADDR"
	OpsAddrVar    = "EDGE_API_OPS_ADDR"
	LedgerAddrVar = "EDGE_API_LEDGER_ADDR"
	// TokenKeyVar is the key that signs the internal token: Ed25519, base64 of the DER (PKCS#8) form.
	TokenKeyVar = "EDGE_API_TOKEN_PRIVATE_KEY" //nolint:gosec // The name of the variable, not a key.
	// OTLPEndpointVar is OpenTelemetry's own name. The exporters read it, and the other OTEL_* variables, themselves.
	OTLPEndpointVar = "OTEL_EXPORTER_OTLP_ENDPOINT"

	// DBURLVar switches on edge-api's own store and with it the signature checks. Without it edge-api serves the
	// development route only.
	DBURLVar            = "EDGE_API_DB_URL"
	DBUserVar           = "EDGE_API_DB_USER"
	DBPasswordVar       = "EDGE_API_DB_PASSWORD" //nolint:gosec // The name of a variable, not a password.
	DBPoolSizeVar       = "EDGE_API_DB_POOL_SIZE"
	DBMigratorUserVar   = "EDGE_API_DB_MIGRATOR_USER"
	DBMigratorPasswdVar = "EDGE_API_DB_MIGRATOR_PASSWORD" //nolint:gosec // The name of a variable, not a password.
	KMSKeyVar           = "EDGE_API_KMS_KEY_ID"
	TokenSecretVar      = "EDGE_API_TOKEN_KEY_SECRET_ID" //nolint:gosec // The name of a variable, not a secret.
	BankSecretVar       = "EDGE_API_BANK_SECRET_ID"      //nolint:gosec // The name of a variable, not a secret.
)

// minBankSecret is the shortest secret that may check the bank's calls outside local and ci: the size of the hash.
const minBankSecret = 32

// devDatabasePassword says whether a password is one of those committed in infra/compose/dev.env for edge's roles.
func devDatabasePassword(password string) bool {
	switch password {
	case "dev-only-edge", "dev-only-edge-migrator", "dev-only-edge-checker":
		return true
	}
	return false
}

// devBankSecret is the bank's development secret, committed in infra/terraform. Everybody knows it, so only the local
// and ci profiles may check with it.
const devBankSecret = "dev-only-bank-api-secret" //nolint:gosec // Public on purpose.

// Store is what edge-api's own database and the signature checks need.
type Store struct {
	URL      string
	User     string
	Password string
	PoolSize int32
	// KMSKeyID encrypts the secrets of API keys.
	KMSKeyID string
	// TokenSecretID and BankSecretID name secrets in Secrets Manager.
	TokenSecretID string
	BankSecretID  string
}

// devPublicKey is the public half of the pair committed in infra/compose/dev.env, base64 of the DER form. Its private
// half is public, so only the local and ci profiles may sign with it. A test fails when it and the file differ.
const devPublicKey = "MCowBQYDK2VwAyEAsK6Zl8jj7fw68oeNRRtmZmDJf8CvKtCc/vf7Clm2nPs=" //nolint:gosec // A public key.

// Config is everything edge-api takes from its environment.
type Config struct {
	Profile    Profile
	HTTPAddr   string
	OpsAddr    string
	LedgerAddr string
	// TokenKey comes from the environment. With a Store it is read from Secrets Manager instead, and is nil here.
	TokenKey ed25519.PrivateKey
	// Store is nil when EDGE_API_DB_URL is not set.
	Store *Store
	// OTLPEndpoint is where telemetry goes. Empty means that nothing is exported.
	OTLPEndpoint string
}

// Load reads and checks the configuration. The error names every variable that is wrong.
func Load(getenv func(string) string) (Config, error) {
	var problems []error
	c := Config{
		Profile:    Profile(getenv(ProfileVar)),
		HTTPAddr:   orDefault(getenv(HTTPAddrVar), ":8080"),
		OpsAddr:    OpsAddr(getenv),
		LedgerAddr: getenv(LedgerAddrVar),

		OTLPEndpoint: getenv(OTLPEndpointVar),
	}

	switch c.Profile {
	case Local, CI, Kind:
	case "":
		problems = append(problems, fmt.Errorf("%s is required: local, ci or kind", ProfileVar))
	default:
		problems = append(problems, fmt.Errorf("%s is %q: it must be local, ci or kind", ProfileVar, c.Profile))
	}

	for _, a := range []struct{ name, value string }{{HTTPAddrVar, c.HTTPAddr}, {OpsAddrVar, c.OpsAddr}} {
		if _, err := port(a.value); err != nil {
			problems = append(problems, fmt.Errorf("%s is %q: it must be [host]:port", a.name, a.value))
		}
	}

	if c.LedgerAddr == "" {
		problems = append(problems, fmt.Errorf("%s is required, for example ledger:9090", LedgerAddrVar))
	} else if host, err := port(c.LedgerAddr); err != nil || host == "" {
		problems = append(problems, fmt.Errorf("%s is %q: it must be host:port", LedgerAddrVar, c.LedgerAddr))
	}

	if getenv(DBURLVar) != "" {
		store, err := loadStore(getenv, c.Profile)
		if err != nil {
			problems = append(problems, err)
		}
		c.Store = &store
	} else if key, err := TokenKey(getenv(TokenKeyVar), c.Profile); err != nil {
		problems = append(problems, fmt.Errorf("%s %w", TokenKeyVar, err))
	} else {
		c.TokenKey = key
	}

	if c.OTLPEndpoint != "" {
		u, err := url.Parse(c.OTLPEndpoint)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			problems = append(problems, fmt.Errorf("%s is %q: it must be an http or https URL",
				OTLPEndpointVar, c.OTLPEndpoint))
		}
	}

	return c, errors.Join(problems...)
}

// OpsAddr is the address of the operations port. The health check needs it without the rest of the configuration.
func OpsAddr(getenv func(string) string) string {
	return orDefault(getenv(OpsAddrVar), ":8082")
}

// TokenKey reads the key that signs internal tokens and refuses the development key outside local and ci. The error
// never holds the value: it is a key.
func TokenKey(value string, profile Profile) (ed25519.PrivateKey, error) {
	key, err := privateKey(value)
	if err != nil {
		return nil, err
	}
	// An unset or unknown profile is not local or ci, so it is refused here too.
	if !profile.DevRoutes() && isDevKey(key) {
		return nil, errors.New("is the committed development key: only local and ci may use it")
	}
	return key, nil
}

// BankSecret refuses an empty secret, and outside local and ci the development secret and a short one. The error never
// holds it.
func BankSecret(value string, profile Profile) ([]byte, error) {
	if value == "" {
		return nil, errors.New("is empty")
	}
	if !profile.DevRoutes() && value == devBankSecret {
		return nil, errors.New("is the committed development secret: only local and ci may use it")
	}
	if !profile.DevRoutes() && len(value) < minBankSecret {
		return nil, fmt.Errorf("is shorter than %d bytes", minBankSecret)
	}
	return []byte(value), nil
}

func loadStore(getenv func(string) string, profile Profile) (Store, error) {
	var problems []error
	s := Store{
		URL:           getenv(DBURLVar),
		User:          orDefault(getenv(DBUserVar), "edge_app"),
		Password:      getenv(DBPasswordVar),
		PoolSize:      8,
		KMSKeyID:      orDefault(getenv(KMSKeyVar), "alias/atlas-api-secrets"),
		TokenSecretID: orDefault(getenv(TokenSecretVar), "atlas/edge-api/token-signing-key"),
		BankSecretID:  orDefault(getenv(BankSecretVar), "atlas/bank/api-signing-secret"),
	}
	if !databaseURL(s.URL) {
		problems = append(problems, fmt.Errorf("%s must be a postgres:// URL", DBURLVar))
	}
	// The value is never part of the message.
	if !profile.DevRoutes() && (s.Password == "" || devDatabasePassword(s.Password)) {
		problems = append(problems, fmt.Errorf(
			"%s is empty or a committed development password: only local and ci may use one", DBPasswordVar))
	}
	if v := getenv(DBPoolSizeVar); v != "" {
		// Parsed at the width the pool takes, so that no large number wraps into the range.
		n, err := strconv.ParseInt(v, 10, 32)
		if err != nil || n < 1 || n > 50 {
			problems = append(problems, fmt.Errorf("%s is %q: it must be a number from 1 to 50", DBPoolSizeVar, v))
		}
		s.PoolSize = int32(n)
	}
	return s, errors.Join(problems...)
}

// Migration is what "edge-api migrate" needs: the database and the migrator's login.
type Migration struct {
	URL, User, Password string
}

// LoadMigration reads the settings of the migration step.
func LoadMigration(getenv func(string) string) (Migration, error) {
	m := Migration{
		URL: getenv(DBURLVar), User: getenv(DBMigratorUserVar), Password: getenv(DBMigratorPasswdVar),
	}
	var problems []error
	if !databaseURL(m.URL) {
		problems = append(problems, fmt.Errorf("%s must be a postgres:// URL", DBURLVar))
	}
	if m.User == "" {
		problems = append(problems, fmt.Errorf("%s is required", DBMigratorUserVar))
	}
	return m, errors.Join(problems...)
}

// databaseURL never puts the value into a message: a URL can carry a password.
func databaseURL(value string) bool {
	u, err := url.Parse(value)
	return err == nil && (u.Scheme == "postgres" || u.Scheme == "postgresql") && u.Host != ""
}

// privateKey reads an Ed25519 private key.
func privateKey(value string) (ed25519.PrivateKey, error) {
	if value == "" {
		return nil, errors.New("is required: an Ed25519 private key in base64 DER")
	}
	der, err := base64.StdEncoding.DecodeString(value)
	if err == nil {
		var parsed any
		parsed, err = x509.ParsePKCS8PrivateKey(der)
		if key, ok := parsed.(ed25519.PrivateKey); err == nil && ok {
			return key, nil
		}
	}
	return nil, errors.New("is not an Ed25519 private key in base64 DER")
}

func isDevKey(key ed25519.PrivateKey) bool {
	der, err := x509.MarshalPKIXPublicKey(key.Public())
	return err == nil && base64.StdEncoding.EncodeToString(der) == devPublicKey
}

// port checks a [host]:port address and returns its host.
func port(addr string) (string, error) {
	host, p, err := net.SplitHostPort(addr)
	if err != nil {
		return "", err
	}
	if _, err := strconv.ParseUint(p, 10, 16); err != nil {
		return "", err
	}
	return host, nil
}

func orDefault(value, fallback string) string {
	if value == "" {
		return fallback
	}
	return value
}
