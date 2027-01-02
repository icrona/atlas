package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
)

// fakeAWS answers the three calls of KMS and Secrets Manager that edge-api makes, in their JSON protocol, so that
// the real SDK and adapters run. A wrapped data key is the key with every bit flipped: not a secret, only not the key.
type fakeAWS struct {
	kmsDown atomic.Bool

	mu       sync.Mutex
	secrets  map[string]string
	decrypts int
}

func flip(b []byte) []byte {
	out := bytes.Clone(b)
	for i := range out {
		out[i] ^= 0xff
	}
	return out
}

func (f *fakeAWS) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	var in struct {
		CiphertextBlob []byte
		KeyId          string //nolint:revive // The name on the wire.
		SecretId       string //nolint:revive // The name on the wire.
	}
	_ = json.NewDecoder(r.Body).Decode(&in)
	fail := func(status int, kind string) {
		w.Header().Set("X-Amzn-Errortype", kind)
		w.WriteHeader(status)
		_, _ = w.Write([]byte(`{"__type":"` + kind + `"}`))
	}
	answer := func(v any) {
		w.Header().Set("Content-Type", "application/x-amz-json-1.1")
		_ = json.NewEncoder(w).Encode(v)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	switch target := r.Header.Get("X-Amz-Target"); {
	case target == "secretsmanager.GetSecretValue":
		value, ok := f.secrets[in.SecretId]
		if !ok {
			fail(http.StatusBadRequest, "ResourceNotFoundException")
			return
		}
		answer(map[string]any{"Name": in.SecretId, "SecretString": value})
	case f.kmsDown.Load():
		fail(http.StatusBadRequest, "DisabledException")
	// Only the configured key answers, for both calls.
	case in.KeyId != "alias/atlas-api-secrets":
		fail(http.StatusBadRequest, "NotFoundException")
	case target == "TrentService.GenerateDataKey":
		key := make([]byte, 32)
		_, _ = rand.Read(key)
		answer(map[string]any{"KeyId": "k", "Plaintext": key, "CiphertextBlob": flip(key)})
	case target == "TrentService.Decrypt":
		f.decrypts++
		answer(map[string]any{"KeyId": "k", "Plaintext": flip(in.CiphertextBlob)})
	default:
		fail(http.StatusBadRequest, "UnknownOperationException")
	}
}

// startAWS points the SDK of this process at a fake, with the credentials any emulator accepts.
func startAWS(t *testing.T, secrets map[string]string) *fakeAWS {
	t.Helper()
	fake := &fakeAWS{secrets: secrets}
	server := httptest.NewServer(fake)
	t.Cleanup(server.Close)
	for name, value := range map[string]string{ //nolint:gosec // Dummy credentials of a fake.
		"AWS_ENDPOINT_URL": server.URL, "AWS_REGION": "ap-southeast-1", "AWS_ACCESS_KEY_ID": "test",
		"AWS_SECRET_ACCESS_KEY": "test", "AWS_MAX_ATTEMPTS": "1", "AWS_EC2_METADATA_DISABLED": "true",
		// So that no file of the person who runs the tests changes them.
		"AWS_CONFIG_FILE": "/dev/null", "AWS_SHARED_CREDENTIALS_FILE": "/dev/null", "AWS_PROFILE": "",
	} {
		t.Setenv(name, value)
	}
	return fake
}
