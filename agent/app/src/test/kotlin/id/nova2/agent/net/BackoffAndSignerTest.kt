package id.nova2.agent.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class BackoffTest {
    @Test
    fun `ceiling doubles from 1s base`() {
        assertEquals(1_000L, Backoff.ceiling(1))
        assertEquals(2_000L, Backoff.ceiling(2))
        assertEquals(4_000L, Backoff.ceiling(3))
        assertEquals(8_000L, Backoff.ceiling(4))
    }

    @Test
    fun `ceiling caps at 60s`() {
        // 1,2,4,8,16,32,60 (cap) — cap applies from attempt 7
        assertEquals(32_000L, Backoff.ceiling(6))
        assertEquals(60_000L, Backoff.ceiling(7))
        assertEquals(60_000L, Backoff.ceiling(100))
    }

    @Test
    fun `jitter stays within ceiling`() {
        val rng = SecureRandom()
        repeat(200) {
            val d = Backoff.delayMillis(it % 12 + 1, rng)
            assertTrue("delay $d negative", d >= 0)
            assertTrue("delay $d exceeds cap", d < Backoff.CAP_MS)
        }
    }

    @Test
    fun `full jitter fraction 0 and 1`() {
        assertEquals(0L, Backoff.delayMillis(1, 0.0))
        assertEquals(999L, Backoff.delayMillis(1, 0.999))
        assertEquals(59_940L, Backoff.delayMillis(7, 0.999))
    }

    @Test
    fun `attempt below 1 treated as 0`() {
        assertEquals(1_000L, Backoff.ceiling(0))
        assertEquals(1_000L, Backoff.ceiling(-5))
    }
}

class RequestSignerTest {
    private class FixedKey : RequestSigner.KeyProvider {
        override fun sign(data: ByteArray): ByteArray = data.copyOf().also { it[0] = 0x5a }
    }

    @Test
    fun `nonce is 16-char hex`() {
        val s = RequestSigner(FixedKey())
        repeat(100) {
            val n = s.newNonce()
            assertEquals(16, n.length)
            assertTrue(n.all { it.isDigit() || it in 'a'..'f' })
        }
    }

    @Test
    fun `nonces are unique across 10k draws`() {
        val s = RequestSigner(FixedKey())
        val seen = HashSet<String>(10_000)
        repeat(10_000) { assertTrue(seen.add(s.newNonce())) }
    }

    @Test
    fun `sign fills empty nonce and sig`() {
        val s = RequestSigner(FixedKey())
        val env = Envelope(t = "ping", d = "d1", ts = 1L, n = "")
        s.sign(env)
        assertEquals(16, env.n.length)
        assertEquals(0x5a, env.sig!![0].toInt())
        assertEquals(env.signBytes().size, env.sig!!.size)
    }

    @Test
    fun `sign keeps existing nonce`() {
        val s = RequestSigner(FixedKey())
        val env = Envelope(t = "ping", d = "d1", ts = 1L, n = "ffffffffffffffff")
        s.sign(env)
        assertEquals("ffffffffffffffff", env.n)
    }
}
