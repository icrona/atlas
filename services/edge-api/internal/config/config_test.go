package config

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"os"
	"reflect"
	"strings"
	"testing"
)

func env(values map[string]string) func(string) string {
	return func(name string) string { return values[name] }
}

// newKey returns a key and the way it is written in the environment.
func newKey(t *testing.T) (ed25519.PrivateKey, string) {
	t.Helper()
	_, key, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	return key, base64.StdEncoding.EncodeToString(der)
}

func TestLoadUsesTheDefaults(t *testing.T) {
	key, written := newKey(t)
	c, err := Load(env(map[string]string{ProfileVar: "local", LedgerAddrVar: "ledger:9090", TokenKeyVar: written}))
	if err != nil {
		t.Fatal(err)
	}
	want := Config{Profile: Local, HTTPAddr: ":8080", OpsAddr: ":8082", LedgerAddr: "ledger:9090", TokenKey: key}
	if !reflect.DeepEqual(c, want) {
		t.Fatalf("got %+v, want %+v", c, want)
	}
}

func TestLoadNamesWhatIsWrong(t *testing.T) {
	cases := map[string]struct {
		env  map[string]string
		want []string
	}{
		"nothing set": {nil, []string{ProfileVar, LedgerAddrVar, TokenKeyVar}},
		//nolint:gosec // Not a key: the point of the case.
		"not a key":       {map[string]string{TokenKeyVar: "bm90IGEga2V5"}, []string{TokenKeyVar}},
		"unknown profile": {map[string]string{ProfileVar: "prod", LedgerAddrVar: "ledger:9090"}, []string{ProfileVar}},
		"bad addresses": {
			map[string]string{ProfileVar: "ci", LedgerAddrVar: ":9090", HTTPAddrVar: "8080", OpsAddrVar: ":http"},
			[]string{LedgerAddrVar, HTTPAddrVar, OpsAddrVar},
		},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := Load(env(tc.env))
			if err == nil {
				t.Fatal("no error")
			}
			for _, variable := range tc.want {
				if !strings.Contains(err.Error(), variable) {
					t.Errorf("%q does not name %s", err, variable)
				}
			}
		})
	}
}

// devEnv reads one value of the committed development settings.
func devEnv(t *testing.T, name string) string {
	t.Helper()
	raw, err := os.ReadFile("../../../../infra/compose/dev.env")
	if err != nil {
		t.Fatal(err)
	}
	for _, line := range strings.Split(string(raw), "\n") {
		if value, ok := strings.CutPrefix(line, name+"="); ok {
			return value
		}
	}
	t.Fatalf("no %s", name)
	return ""
}

func TestOnlyLocalAndCISignWithTheDevelopmentKey(t *testing.T) {
	if got := devEnv(t, "LEDGER_EDGE_API_PUBLIC_KEY"); got != devPublicKey {
		t.Fatalf("dev.env has %s", got)
	}
	development := devEnv(t, TokenKeyVar)
	_, other := newKey(t)
	values := map[string]string{LedgerAddrVar: "ledger:9090"}

	for _, tc := range []struct {
		profile, key string
		starts       bool
	}{
		{"local", development, true},
		{"ci", development, true},
		{"kind", development, false},
		{"kind", other, true},
		{"", development, false},
		{"prod", development, false},
	} {
		values[ProfileVar], values[TokenKeyVar] = tc.profile, tc.key

		c, err := Load(env(values))

		refused := err != nil && strings.Contains(err.Error(), "development key")
		if tc.starts && err != nil || !tc.starts && (!refused || c.TokenKey != nil) {
			t.Errorf("profile %q: %v", tc.profile, err)
		}
	}
}

func TestOnlyLocalAndCIHaveDevRoutes(t *testing.T) {
	for profile, want := range map[Profile]bool{Local: true, CI: true, Kind: false, "": false} {
		if got := profile.DevRoutes(); got != want {
			t.Errorf("profile %q: DevRoutes() = %v, want %v", profile, got, want)
		}
	}
}

func TestTelemetryExportNeedsAnEndpoint(t *testing.T) {
	_, written := newKey(t)
	values := map[string]string{ProfileVar: "local", LedgerAddrVar: "ledger:9090", TokenKeyVar: written}
	if c, err := Load(env(values)); err != nil || c.OTLPEndpoint != "" {
		t.Errorf("unset: %q, %v", c.OTLPEndpoint, err)
	}
	values[OTLPEndpointVar] = "http://otel-collector:4318"
	if c, err := Load(env(values)); err != nil || c.OTLPEndpoint != values[OTLPEndpointVar] {
		t.Errorf("set: %q, %v", c.OTLPEndpoint, err)
	}
	values[OTLPEndpointVar] = "otel-collector:4318"
	if _, err := Load(env(values)); err == nil || !strings.Contains(err.Error(), OTLPEndpointVar) {
		t.Errorf("without a scheme: %v", err)
	}
}
