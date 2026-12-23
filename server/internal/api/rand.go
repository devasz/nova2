package api

import "crypto/rand"

// randReader is swappable for deterministic tests.
var randReader = rand.Reader
