package api

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"testing"

	"github.com/fxamacker/cbor/v2"
	"github.com/stretchr/testify/require"
)

func testKey(t *testing.T) *ecdsa.PrivateKey {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	return k
}

func TestSignVerifyRoundtrip(t *testing.T) {
	key := testKey(t)
	env := &Envelope{
		V: 2, T: TypeStreamFrame, Seq: 3, D: "d-1", Ts: 1700000000000,
		N: "0123456789abcdef", CG: 1, CID: "c1",
		P: StreamFramePayload{F: 1, Key: true, Ts: 1700000000000, B: []byte("framebytes")},
	}
	require.NoError(t, Sign(env, key))
	ok, err := Verify(env, &key.PublicKey)
	require.NoError(t, err)
	require.True(t, ok)
}

func TestVerifyTamperedPayload(t *testing.T) {
	key := testKey(t)
	env := &Envelope{V: 2, T: TypePing, Seq: 0, D: "d", Ts: 1, N: "aaaaaaaaaaaaaaaa"}
	require.NoError(t, Sign(env, key))
	env.D = "d2" // tamper
	ok, err := Verify(env, &key.PublicKey)
	require.NoError(t, err)
	require.False(t, ok)
}

func TestSignBytesFormat(t *testing.T) {
	// §1: utf8(v|t|seq|d|ts|n|cg|cid) + raw payload bstr.
	env := &Envelope{V: 2, T: "x", Seq: 7, D: "dev", Ts: 42, N: "nn", CG: 3, CID: "cc",
		P: []byte{0x01, 0x02}}
	msg, err := signString(env)
	require.NoError(t, err)
	require.Equal(t, append([]byte("2|x|7|dev|42|nn|3|cc"), 1, 2), msg)
}

func TestSignBytesCanonicalPayload(t *testing.T) {
	// Non-bstr payload → canonical CBOR appended.
	env := &Envelope{V: 2, T: "x", Seq: 0, D: "d", Ts: 0, N: "n", CG: 0,
		P: map[string]any{"a": int64(1)}}
	msg, err := signString(env)
	require.NoError(t, err)
	want, _ := cbor.Marshal(map[string]any{"a": int64(1)})
	require.True(t, bytes.HasSuffix(msg, want))
}

func TestEncodeDecodeRoundtrip(t *testing.T) {
	env := &Envelope{V: 2, T: "hello", Seq: 1, D: "dev", Ts: 99, N: "n0nce", CG: 0,
		P: HelloPayload{Proto: 2, Device: DevModel{Model: "Pixel", SdkInt: 36}}}
	raw, err := Encode(env)
	require.NoError(t, err)
	got, err := Decode(raw)
	require.NoError(t, err)
	require.Equal(t, env.T, got.T)
	require.Equal(t, env.D, got.D)
}

func TestSignMatchesManualECDSA(t *testing.T) {
	// Cross-check: our Sign output verifies against manual sha256(signString).
	key := testKey(t)
	env := &Envelope{V: 2, T: "t", Seq: 0, D: "d", Ts: 5, N: "1234567890abcdef"}
	require.NoError(t, Sign(env, key))
	msg, _ := signString(env)
	h := sha256.Sum256(msg)
	require.True(t, ecdsa.VerifyASN1(&key.PublicKey, h[:], env.Sig))
}
