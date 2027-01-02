package config

import (
	"os"
	"strings"
	"testing"
)

func env(values map[string]string) func(string) string {
	return func(name string) string { return values[name] }
}

func valid() map[string]string {
	//nolint:gosec // Not a secret.
	return map[string]string{ProfileVar: "local", URLVar: "http://edge-api:8080/bank/v1/credit-notifications",
		SecretVar: "some-other-secret"}
}

func TestSlice11ConfigurationDefaults(t *testing.T) {
	c, err := Load(env(valid()))
	if err != nil {
		t.Fatal(err)
	}
	if c.HTTPAddr != ":8080" || c.DBPath != "/data/bank-sim.db" {
		t.Errorf("%+v", c)
	}
}

func TestSlice11ConfigurationNamesWhatIsWrong(t *testing.T) {
	_, err := Load(env(map[string]string{URLVar: "edge-api:8080", HTTPAddrVar: "8080", OTLPEndpointVar: "collector"}))
	if err == nil {
		t.Fatal("no error")
	}
	for _, name := range []string{ProfileVar, URLVar, SecretVar, HTTPAddrVar, OTLPEndpointVar} {
		if !strings.Contains(err.Error(), name) {
			t.Errorf("%q does not name %s", err, name)
		}
	}
}

func TestSlice11OnlyLocalAndCIAcceptTheDevelopmentSecret(t *testing.T) {
	raw, err := os.ReadFile("../../../../infra/compose/dev.env")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), "\n"+SecretVar+"="+devSecret+"\n") {
		t.Fatal("dev.env has another development secret than the one that is refused")
	}
	for profile, starts := range map[string]bool{"local": true, "ci": true, "kind": false, "prod": false, "": false} {
		values := valid()
		values[ProfileVar], values[SecretVar] = profile, devSecret

		_, err := Load(env(values))

		if (err == nil) != starts {
			t.Errorf("profile %q: %v", profile, err)
		}
		if err != nil && strings.Contains(err.Error(), devSecret) {
			t.Errorf("profile %q: the error repeats the secret", profile)
		}
	}
}
