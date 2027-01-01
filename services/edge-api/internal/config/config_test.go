package config

import (
	"strings"
	"testing"
)

func env(values map[string]string) func(string) string {
	return func(name string) string { return values[name] }
}

func TestLoadUsesTheDefaults(t *testing.T) {
	c, err := Load(env(map[string]string{ProfileVar: "local", LedgerAddrVar: "ledger:9090"}))
	if err != nil {
		t.Fatal(err)
	}
	want := Config{Profile: Local, HTTPAddr: ":8080", OpsAddr: ":8082", LedgerAddr: "ledger:9090"}
	if c != want {
		t.Fatalf("got %+v, want %+v", c, want)
	}
}

func TestLoadNamesWhatIsWrong(t *testing.T) {
	cases := map[string]struct {
		env  map[string]string
		want []string
	}{
		"nothing set":     {nil, []string{ProfileVar, LedgerAddrVar}},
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

func TestOnlyLocalAndCIHaveDevRoutes(t *testing.T) {
	for profile, want := range map[Profile]bool{Local: true, CI: true, Kind: false, "": false} {
		if got := profile.DevRoutes(); got != want {
			t.Errorf("profile %q: DevRoutes() = %v, want %v", profile, got, want)
		}
	}
}

func TestTelemetryExportNeedsAnEndpoint(t *testing.T) {
	values := map[string]string{ProfileVar: "local", LedgerAddrVar: "ledger:9090"}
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
