package id.nova2.agent.net

import java.security.SecureRandom

/** Per-frame 16-char hex nonce (CONTRACTS §1) via CSPRNG. */
class RequestSigner(private val key: KeyProvider) {
    private val rng = SecureRandom()

    fun newNonce(): String {
        val b = ByteArray(8)
        rng.nextBytes(b)
        return b.toHex()
    }

    /** Signs the envelope in place: fills `n` (if unset) and `sig`. */
    fun sign(env: Envelope) {
        if (env.n.isEmpty()) env.n = newNonce()
        env.sig = key.sign(env.signBytes())
    }
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /** Minimal signing surface so JVM tests and other slices don't need AndroidKeyStore. */
    interface KeyProvider {
        fun sign(data: ByteArray): ByteArray
    }
}
