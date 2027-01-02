// Package config reads the configuration of bank-sim from the environment.
package config

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
)

// The environment variables.
const (
	ProfileVar      = "ATLAS_PROFILE"
	URLVar          = "BANK_SIM_ATLAS_URL"
	SecretVar       = "BANK_SIM_SIGNING_SECRET" //nolint:gosec // The name of a variable, not a secret.
	HTTPAddrVar     = "BANK_SIM_HTTP_ADDR"
	DBPathVar       = "BANK_SIM_DB_PATH"
	OTLPEndpointVar = "OTEL_EXPORTER_OTLP_ENDPOINT"

	// devSecret is committed in infra/compose/dev.env, so everybody knows it.
	devSecret = "dev-only-bank-api-secret" //nolint:gosec // Public on purpose, and refused outside local and ci.

	defaultHTTPAddr = ":8080"
	defaultDBPath   = "/data/bank-sim.db"
)

// Config is what bank-sim needs to start.
type Config struct {
	Profile      string
	AtlasURL     string
	Secret       string
	HTTPAddr     string
	DBPath       string
	OTLPEndpoint string
}

// HTTPAddr is the address of the API, read alone by the health check.
func HTTPAddr(getenv func(string) string) string {
	return orDefault(getenv(HTTPAddrVar), defaultHTTPAddr)
}

// Load reads and checks every variable. The error names all that is wrong, and never the secret.
func Load(getenv func(string) string) (Config, error) {
	c := Config{
		Profile:      getenv(ProfileVar),
		AtlasURL:     getenv(URLVar),
		Secret:       getenv(SecretVar),
		HTTPAddr:     HTTPAddr(getenv),
		DBPath:       orDefault(getenv(DBPathVar), defaultDBPath),
		OTLPEndpoint: getenv(OTLPEndpointVar),
	}
	var wrong []error

	development := c.Profile == "local" || c.Profile == "ci"
	if !development && c.Profile != "kind" {
		wrong = append(wrong, fmt.Errorf("%s must be local, ci or kind", ProfileVar))
	}
	switch {
	case c.Secret == "":
		wrong = append(wrong, fmt.Errorf("%s is not set", SecretVar))
	case c.Secret == devSecret && !development:
		wrong = append(wrong, fmt.Errorf("%s is the development secret, which only local and ci accept", SecretVar))
	}
	if u, err := url.Parse(c.AtlasURL); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" ||
		u.User != nil || u.Fragment != "" {
		wrong = append(wrong, fmt.Errorf("%s must be a http or https URL with a host", URLVar))
	}
	if _, port, err := net.SplitHostPort(c.HTTPAddr); err != nil {
		wrong = append(wrong, fmt.Errorf("%s must be host:port or :port", HTTPAddrVar))
	} else if _, err := strconv.ParseUint(port, 10, 16); err != nil {
		wrong = append(wrong, fmt.Errorf("%s must end in a port number", HTTPAddrVar))
	}
	if c.OTLPEndpoint != "" {
		if u, err := url.Parse(c.OTLPEndpoint); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			wrong = append(wrong, fmt.Errorf("%s must be a URL such as http://localhost:4318", OTLPEndpointVar))
		}
	}

	if len(wrong) > 0 {
		return Config{}, errors.Join(wrong...)
	}
	return c, nil
}

func orDefault(value, fallback string) string {
	if value == "" {
		return fallback
	}
	return value
}
