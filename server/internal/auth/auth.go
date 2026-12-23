// Package auth: operator bearer middleware, per-device nonce replay defense,
// and KeyMint attestation structure checks (T14 server side).
package auth

import (
	"crypto/x509"
	"encoding/asn1"
	"github.com/fxamacker/cbor/v2"
	"net/http"
	"strings"
	"sync"
	"time"
)

// Bearer wraps an operator token check.
func Bearer(token string, next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		auth := r.Header.Get("Authorization")
		const prefix = "Bearer "
		if !strings.HasPrefix(auth, prefix) || strings.TrimPrefix(auth, prefix) != token {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":"unauthorized"}`))
			return
		}
		next(w, r)
	}
}

// BearerFromProto extracts the operator token from a WS handshake's
// Sec-WebSocket-Protocol values: either one element "bearer,<token>" (single
// header) or two elements ["bearer","<token>"] (Dialer.Subprotocols form).
func BearerFromProto(protocols []string) string {
	for i, p := range protocols {
		parts := strings.SplitN(strings.TrimSpace(p), ",", 2)
		if len(parts) == 2 && strings.TrimSpace(parts[0]) == "bearer" {
			return strings.TrimSpace(parts[1])
		}
		if len(parts) == 1 && parts[0] == "bearer" && i+1 < len(protocols) {
			return strings.TrimSpace(protocols[i+1])
		}
	}
	return ""
}

// NonceCache: LRU-bounded map with per-entry TTL. Replayed nonce = true.
type NonceCache struct {
	mu      sync.Mutex
	entries map[string]*nonceEntry
	order   []string // FIFO order of insertion (approximates LRU)
	max     int
	ttl     time.Duration
}

type nonceEntry struct {
	expires int64
}

func NewNonceCache(max int, ttl time.Duration) *NonceCache {
	return &NonceCache{entries: make(map[string]*nonceEntry), max: max, ttl: ttl}
}

// Add records a nonce. Returns true if it was already seen (replay).
func (c *NonceCache) Add(nonce string) bool {
	now := time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	if _, ok := c.entries[nonce]; ok {
		return true
	}
	if len(c.order) >= c.max {
		oldest := c.order[0]
		c.order = c.order[1:]
		delete(c.entries, oldest)
	}
	c.entries[nonce] = &nonceEntry{expires: now.Add(c.ttl).Unix()}
	c.order = append(c.order, nonce)
	// TTL sweep (cheap, piggybacked).
	if len(c.order)%128 == 0 {
		nowU := now.Unix()
		kept := c.order[:0]
		for _, k := range c.order {
			if e, ok := c.entries[k]; ok && e.expires > nowU {
				kept = append(kept, k)
			} else {
				delete(c.entries, k)
			}
		}
		c.order = kept
	}
	return false
}

// Skew is the accepted clock skew for frame timestamps.
const Skew = 120 * time.Second

// TimestampOK reports |now-ts| within skew.
func TimestampOK(ts int64, now time.Time) bool {
	d := now.UnixMilli() - ts
	if d < 0 {
		d = -d
	}
	return d <= Skew.Milliseconds()
}

// attestExtOID is the Android KeyMint attestation extension.
var attestExtOID = asn1.ObjectIdentifier{1, 3, 6, 1, 4, 1, 11129, 2, 1, 17}

// AttestationResult reports the loose structure check outcome.
type AttestationResult struct {
	OK       bool
	CertLen  int
	Problems []string
}

// CheckAttestation validates structure only: CBOR array of DER certs,
// leaf parses as X.509, attestation extension present. Never inspects
// chain trust (lab mode; v2 hardening).
func CheckAttestation(chain []byte) AttestationResult {
	res := AttestationResult{}
	if len(chain) == 0 {
		res.Problems = append(res.Problems, "empty chain")
		return res
	}
	var certs [][]byte
	if err := cbor.Unmarshal(chain, &certs); err != nil {
		// Maybe raw DER leaf instead of a CBOR array.
		certs = [][]byte{chain}
	}
	if len(certs) == 0 {
		res.Problems = append(res.Problems, "no certs in chain")
		return res
	}
	res.CertLen = len(certs)
	leaf, err := x509.ParseCertificate(certs[0])
	if err != nil {
		res.Problems = append(res.Problems, "leaf parse: "+err.Error())
		return res
	}
	found := false
	for _, ext := range leaf.Extensions {
		if ext.Id.Equal(attestExtOID) {
			found = true
			break
		}
	}
	if !found {
		res.Problems = append(res.Problems, "attestation extension missing")
	}
	res.OK = found
	return res
}
