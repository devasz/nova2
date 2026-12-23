package id.nova2.agent.net

import com.upokecenter.cbor.CBORObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeTest {

    private fun sampleEnv(p: CBORObject? = null) = Envelope(
        v = 2, t = "telemetry.batch", seq = 42, d = "123e4567-e89b-12d3-a456-426614174000",
        ts = 1700000000000L, n = "aabbccddeeff0011", cg = 7, cid = "corr-1", p = p,
    )

    @Test
    fun `round trip without payload`() {
        val env = sampleEnv()
        val back = Envelope.decode(env.encode())
        assertEquals(env.v, back.v)
        assertEquals(env.t, back.t)
        assertEquals(env.seq, back.seq)
        assertEquals(env.d, back.d)
        assertEquals(env.ts, back.ts)
        assertEquals(env.n, back.n)
        assertEquals(env.cg, back.cg)
        assertEquals(env.cid, back.cid)
        assertNull(back.sig)
        assertNull(back.p)
    }

    @Test
    fun `round trip with map payload`() {
        val p = CBORObject.NewMap()
        p.set("ok", CBORObject.FromObject(true))
        p.set("err", CBORObject.FromObject("none"))
        val env = sampleEnv(p)
        val back = Envelope.decode(env.encode())
        assertTrue(back.p!!.get("ok").AsBoolean())
        assertEquals("none", back.p.get("err").AsString())
    }

    @Test
    fun `round trip with bstr payload and sig`() {
        val env = sampleEnv(CBORObject.FromObject(byteArrayOf(1, 2, 3, 4)))
        env.sig = byteArrayOf(9, 8, 7)
        val back = Envelope.decode(env.encode())
        assertArrayEquals(byteArrayOf(9, 8, 7), back.sig)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), back.p!!.GetByteString())
    }

    @Test
    fun `encode is deterministic`() {
        val env = sampleEnv(CBORObject.FromObject(1L))
        assertArrayEquals(env.encode(), env.encode())
    }

    @Test
    fun `signBytes canonical form - map payload`() {
        val p = CBORObject.NewMap()
        p.set("b", CBORObject.FromObject(1L))
        p.set("aa", CBORObject.FromObject(2L))
        val env = sampleEnv(p)
        val sb = env.signBytes()
        val head = ("2|telemetry.batch|42|123e4567-e89b-12d3-a456-426614174000|1700000000000|" +
            "aabbccddeeff0011|7|corr-1").toByteArray(Charsets.UTF_8)
        // canonical CBOR of {"b":1,"aa":2}: key order is length-first then bytewise
        val expectedTail = byteArrayOf(
            0xa2.toByte(),
            0x61, 0x62, 0x01, // "b":1
            0x62, 0x61, 0x61, 0x02, // "aa":2
        )
        val expected = head + expectedTail
        assertArrayEquals(expected, sb)
    }

    @Test
    fun `signBytes uses raw bytes for bstr payload`() {
        val raw = byteArrayOf(0xde.toByte(), 0xad.toByte())
        val env = sampleEnv(CBORObject.FromObject(raw))
        val sb = env.signBytes()
        val head = sb.copyOfRange(0, sb.size - raw.size)
        assertArrayEquals(raw, sb.copyOfRange(sb.size - raw.size, sb.size))
        assertArrayEquals(
            ("2|telemetry.batch|42|123e4567-e89b-12d3-a456-426614174000|1700000000000|" +
                "aabbccddeeff0011|7|corr-1").toByteArray(Charsets.UTF_8),
            head,
        )
    }

    @Test
    fun `signBytes stable across encode-decode round trip`() {
        val p = CBORObject.NewMap()
        p.set("kind", CBORObject.FromObject("tap"))
        p.set("x", CBORObject.FromObject(10L))
        val env = sampleEnv(p)
        val before = env.signBytes()
        val back = Envelope.decode(env.encode())
        assertArrayEquals(before, back.signBytes())
    }

    @Test
    fun `signBytes empty cid`() {
        val env = Envelope(t = "ping", d = "d1", ts = 1L, n = "n")
        assertArrayEquals(
            "2|ping|0|d1|1|n|0|".toByteArray(Charsets.UTF_8),
            env.signBytes(),
        )
    }

    @Test
    fun `null payload omitted from wire map`() {
        val env = sampleEnv()
        val decoded = CborCodec.decode(env.encode())
        assertFalse(decoded.ContainsKey("p"))
        assertFalse(decoded.ContainsKey("sig"))
        assertFalse(decoded.ContainsKey("cid") && decoded.get("cid") == null)
    }
}
