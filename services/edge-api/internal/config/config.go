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
)

// devPublicKey is the public half of the pair committed in infra/compose/dev.env, base64 of the DER form. Its private
// half is public, so only the local and ci profiles may sign with it. A test fails when it and the file differ.
const devPublicKey = "MCowBQYDK2VwAyEAsK6Zl8jj7fw68oeNRRtmZmDJf8CvKtCc/vf7Clm2nPs=" //nolint:gosec // A public key.

// Config is everything edge-api takes from its environment.
type Config struct {
	Profile    Profile
	HTTPAddr   string
	OpsAddr    string
	LedgerAddr string
	TokenKey   ed25519.PrivateKey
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

	if key, err := privateKey(getenv(TokenKeyVar)); err != nil {
		// The value is never part of the message: it is a key.
		problems = append(problems, fmt.Errorf("%s %w", TokenKeyVar, err))
	} else if c.Profile != Local && c.Profile != CI && isDevKey(key) {
		// An unset or unknown profile is not local or ci, so it is refused here too.
		problems = append(problems, fmt.Errorf("%s is the committed development key: only local and ci may use it",
			TokenKeyVar))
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
