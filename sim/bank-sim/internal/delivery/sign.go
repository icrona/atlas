package delivery

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
)

// Signature is the value of the Atlas-Signature header for a bank call. The signed string is
// "{t}.{METHOD}.{path with query}.{bank message id}.{SHA-256 of the body}", as in the public API of the design. The
// message id has no dot, so the string splits in one way only.
func Signature(secret string, t int64, method, pathWithQuery, messageID string, body []byte) string {
	hash := sha256.Sum256(body)
	mac := hmac.New(sha256.New, []byte(secret))
	_, _ = fmt.Fprintf(mac, "%d.%s.%s.%s.%s", t, method, pathWithQuery, messageID, hex.EncodeToString(hash[:]))
	return fmt.Sprintf("t=%d,v1=%s", t, hex.EncodeToString(mac.Sum(nil)))
}
