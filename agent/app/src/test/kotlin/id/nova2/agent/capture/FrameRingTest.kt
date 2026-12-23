package id.nova2.agent.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRingTest {

    private fun config(sps: String = "sps1") = EncodedFrame(
        byteArrayOf(0, 0, 0, 1, 0x67, *sps.toByteArray()), keyFrame = true, tsMs = 1,
    )

    private fun idr(n: Int) = EncodedFrame(
        byteArrayOf(0, 0, 0, 1, 0x65, n.toByte()), keyFrame = true, tsMs = n.toLong() * 10,
    )

    private fun delta(n: Int) = EncodedFrame(
        byteArrayOf(1, 2, 3, 4, 0x41, n.toByte()), keyFrame = false, tsMs = n.toLong() * 10 + 5,
    )

    @Test
    fun `snapshot is empty before any keyframe`() {
        val ring = FrameRing()
        ring.push(delta(1))
        assertTrue(ring.snapshotForLateJoin().isEmpty())
    }

    @Test
    fun `config frame is emitted before IDR in snapshot`() {
        val ring = FrameRing()
        val cfg = config()
        val i = idr(1)
        ring.push(cfg)
        ring.push(i)
        val snap = ring.snapshotForLateJoin()
        assertEquals(listOf(cfg, i), snap)
    }

    @Test
    fun `late joiner gets config then IDR then deltas in order`() {
        val ring = FrameRing()
        val cfg = config()
        val i = idr(1)
        val d1 = delta(1)
        val d2 = delta(2)
        ring.push(cfg)
        ring.push(i)
        ring.push(d1)
        ring.push(d2)
        assertEquals(listOf(cfg, i, d1, d2), ring.snapshotForLateJoin())
    }

    @Test
    fun `new IDR evicts previous chain but keeps latest config`() {
        val ring = FrameRing()
        val cfg1 = config("sps1")
        val i1 = idr(1)
        val d1 = delta(1)
        val cfg2 = config("sps2")
        val i2 = idr(2)
        val d2 = delta(2)
        ring.push(cfg1)
        ring.push(i1)
        ring.push(d1)
        ring.push(cfg2)
        ring.push(i2)
        ring.push(d2)
        // Old chain gone; new snapshot: latest config + newest IDR + its delta.
        assertEquals(listOf(cfg2, i2, d2), ring.snapshotForLateJoin())
        assertNull(null)
    }

    @Test
    fun `deltas evict oldest under capacity pressure, IDR and config retained`() {
        val ring = FrameRing(capacity = 4)
        val cfg = config()
        val i = idr(1)
        ring.push(cfg)
        ring.push(i)
        val deltas = (1..10).map { delta(it) }
        deltas.forEach { ring.push(it) }
        val snap = ring.snapshotForLateJoin()
        // ring holds only the last 4 deltas + config + IDR up front.
        assertEquals(1 + 1 + 4, snap.size)
        assertEquals(cfg, snap[0])
        assertEquals(i, snap[1])
        assertEquals(deltas.takeLast(4), snap.drop(2))
    }

    @Test
    fun `overflow wrap keeps most recent decodable chain`() {
        val ring = FrameRing(capacity = 3)
        val cfg = config()
        ring.push(cfg)
        ring.push(idr(1))
        (1..5).forEach { ring.push(delta(it)) }
        ring.push(idr(2)) // new chain restarts eviction accounting
        val d6 = delta(6)
        ring.push(d6)
        val snap = ring.snapshotForLateJoin()
        assertEquals(listOf(cfg, idr(2), d6), snap)
        assertEquals(1, ring.size)
    }

    @Test
    fun `clear empties everything`() {
        val ring = FrameRing()
        ring.push(config())
        ring.push(idr(1))
        ring.push(delta(1))
        ring.clear()
        assertTrue(ring.snapshotForLateJoin().isEmpty())
        assertEquals(0, ring.size)
    }

    @Test
    fun `duplicate consecutive config frames replace rather than duplicate`() {
        val ring = FrameRing()
        val cfg1 = config("sps1")
        val cfg2 = config("sps2")
        ring.push(cfg1)
        ring.push(cfg2)
        ring.push(idr(1))
        assertEquals(listOf(cfg2, idr(1)), ring.snapshotForLateJoin())
    }

    @Test
    fun `capacity 1 ring keeps IDR and current delta`() {
        val ring = FrameRing(capacity = 1)
        val cfg = config()
        val i = idr(1)
        ring.push(cfg)
        ring.push(i)
        ring.push(delta(1))
        ring.push(delta(2))
        assertEquals(listOf(cfg, i, delta(2)), ring.snapshotForLateJoin())
    }
}
