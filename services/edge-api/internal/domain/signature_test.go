package domain

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strings"
	"testing"
	"time"
)

var message = SignedMessage{
	Method: "POST", PathWithQuery: "/v1/payments?x=1", Slot: "order-1", Body: []byte(`{"a":1}`),
}

// The string is written out here as the design writes it, so that a change to the code does not change the test.
func TestSlice8SignatureIsTheStringOfTheDesign(t *testing.T) {
	body := sha256.Sum256(message.Body)
	mac := hmac.New(sha256.New, []byte("s3cret"))
	_, _ = fmt.Fprintf(mac, "1800000000.POST./v1/payments?x=1.order-1.%s", hex.EncodeToString(body[:]))
	want := "t=1800000000,v1=" + hex.EncodeToString(mac.Sum(nil))

	if got := Sign([]byte("s3cret"), time.Unix(1_800_000_000, 0), message); got != want {
		t.Fatalf("Sign = %s, want %s", got, want)
	}
}

// A GET has an empty slot and no body: the hash is that of the empty string.
func TestSlice8SignatureOfAGetSignsAnEmptySlotAndTheEmptyHash(t *testing.T) {
	const emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
	mac := hmac.New(sha256.New, []byte("s"))
	_, _ = mac.Write([]byte("5.GET./v1/sellers.." + emptyHash))
	want := "t=5,v1=" + hex.EncodeToString(mac.Sum(nil))

	if got := Sign([]byte("s"), time.Unix(5, 0), SignedMessage{Method: "GET", PathWithQuery: "/v1/sellers"}); got != want {
		t.Fatalf("Sign = %s, want %s", got, want)
	}
}

func TestSlice8_22_AChangedPartOfTheRequestIsRefused(t *testing.T) {
	secret := []byte("s3cret")
	signature, err := ParseSignature(Sign(secret, time.Unix(100, 0), message))
	if err != nil {
		t.Fatal(err)
	}
	if !signature.Verify(secret, message) {
		t.Fatal("the signed message is refused")
	}
	for name, change := range map[string]func(*SignedMessage){
		"body":   func(m *SignedMessage) { m.Body = []byte(`{"a":2}`) },
		"path":   func(m *SignedMessage) { m.PathWithQuery = "/v1/payments?x=2" },
		"method": func(m *SignedMessage) { m.Method = "PUT" },
		"key":    func(m *SignedMessage) { m.Slot = "order-2" },
	} {
		changed := message
		change(&changed)
		if signature.Verify(secret, changed) {
			t.Errorf("another %s is accepted", name)
		}
	}
	if signature.Verify([]byte("other"), message) {
		t.Error("another secret is accepted")
	}
}

func TestSlice8_23_OnlyTheHeaderOfTheDesignIsRead(t *testing.T) {
	v := strings.Repeat("a", 64)
	for _, good := range []string{"t=1,v1=" + v, "t=1,v1=" + v + ",v1=" + v} {
		if _, err := ParseSignature(good); err != nil {
			t.Errorf("%q is refused", good)
		}
	}
	for _, bad := range []string{
		"", "t=1", "v1=" + v, "v1=" + v + ",t=1", "t=1,v1=" + v + ",v1=" + v + ",v1=" + v, "t=1, v1=" + v,
		"t=-1,v1=" + v, "t=+1,v1=" + v, "t=,v1=" + v, "t=1.5,v1=" + v, "t=99999999999999999999,v1=" + v,
		"t=1,v1=" + strings.Repeat("A", 64), "t=1,v1=" + v[1:], "t=1,v2=" + v, "t=1,v1=" + v + ",x=1",
	} {
		if _, err := ParseSignature(bad); err == nil {
			t.Errorf("%q is accepted", bad)
		}
	}
}

func TestSlice8SecondSignatureOfARotationIsEnough(t *testing.T) {
	at := time.Unix(100, 0)
	old := Sign([]byte("old"), at, message)
	_, oldValue, _ := strings.Cut(old, ",")
	signature, err := ParseSignature(Sign([]byte("new"), at, message) + "," + oldValue)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{"new", "old"} {
		if !signature.Verify([]byte(secret), message) {
			t.Errorf("the %s secret is refused", secret)
		}
	}
}

func TestSlice8_23_TheWindowIsFiveMinutesEitherSide(t *testing.T) {
	signature, err := ParseSignature(Sign([]byte("s"), time.Unix(10_000, 0), message))
	if err != nil {
		t.Fatal(err)
	}
	for offset, fresh := range map[int64]bool{-301: false, -300: true, 0: true, 300: true, 301: false} {
		if got := signature.Fresh(time.Unix(10_000+offset, 999_999_999)); got != fresh {
			t.Errorf("at %+d seconds Fresh = %v", offset, got)
		}
	}
	far, err := ParseSignature("t=9223372036854775807,v1=" + strings.Repeat("a", 64))
	if err != nil {
		t.Fatal(err)
	}
	if far.Fresh(time.Unix(10_000, 0)) {
		t.Error("a time at the end of the range is fresh")
	}
}

func TestSlice8KeyIdsAndSecretsHaveTheirForm(t *testing.T) {
	id, secret := NewKeyID(), NewSecret()
	if !ValidKeyID(id) || NewKeyID() == id {
		t.Errorf("key id %s", id)
	}
	if ValidKeyID(secret) || strings.Contains(secret, ".") || len(secret) != len("atlsk_")+43 || NewSecret() == secret {
		t.Error("a secret without its form")
	}
	for name, value := range map[string]string{"empty": "", "long": strings.Repeat("é", 201)} {
		if ValidKeyName(value) == nil {
			t.Errorf("the %s name is accepted", name)
		}
	}
	if ValidKeyName(strings.Repeat("é", 200)) != nil {
		t.Error("200 characters are refused")
	}
}
