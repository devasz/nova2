package auth

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestNonceReplay(t *testing.T) {
	c := NewNonceCache(100, time.Minute)
	require.False(t, c.Add("n1"))
	require.True(t, c.Add("n1")) // replay
	require.False(t, c.Add("n2"))
}

func TestNonceEviction(t *testing.T) {
	c := NewNonceCache(3, time.Hour)
	for _, n := range []string{"a", "b", "c"} {
		c.Add(n)
	}
	c.Add("d") // evicts oldest ("a")
	c.mu.Lock()
	_, hasA := c.entries["a"]
	_, hasD := c.entries["d"]
	c.mu.Unlock()
	require.False(t, hasA)
	require.True(t, hasD)
}

func TestTimestampSkew(t *testing.T) {
	now := time.Now()
	require.True(t, TimestampOK(now.UnixMilli(), now))
	require.True(t, TimestampOK(now.Add(-119*time.Second).UnixMilli(), now))
	require.False(t, TimestampOK(now.Add(-121*time.Second).UnixMilli(), now))
	require.False(t, TimestampOK(now.Add(121*time.Second).UnixMilli(), now))
}

func TestBearerFromProto(t *testing.T) {
	require.Equal(t, "tok", BearerFromProto([]string{"bearer,tok"}))
	require.Equal(t, "", BearerFromProto([]string{"other"}))
	require.Equal(t, "", BearerFromProto(nil))
}

func TestAttestationStructure(t *testing.T) {
	// Empty → not OK.
	require.False(t, CheckAttestation(nil).OK)

	// CBOR array with garbage leaf → problem reported.
	res := CheckAttestation([]byte{0x81, 0x01}) // [1]
	require.False(t, res.OK)
	require.NotEmpty(t, res.Problems)
}
