package id.nova2.agent.capture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureContractsTest {

    /** Busy-wait assertion for async collector paths; fails with the last error after timeout. */
    private fun <T> eventually(timeoutMs: Long = 3000, f: () -> T): T {
        val end = System.currentTimeMillis() + timeoutMs
        var last: Throwable? = null
        while (System.currentTimeMillis() < end) {
            try {
                return f()
            } catch (e: AssertionError) {
                last = e
                Thread.sleep(10)
            }
        }
        throw last ?: AssertionError("condition not met in ${timeoutMs}ms")
    }

    // --- StreamConfig validation ---

    @Test
    fun `valid config accepted`() {
        val cfg = StreamConfig(maxFps = 30, maxBitrateKbps = 4000, displayId = 0)
        assertEquals("h264", cfg.codec)
    }

    @Test
    fun `non-h264 codec rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(codec = "hevc", maxFps = 30, maxBitrateKbps = 4000, displayId = 0)
        }
    }

    @Test
    fun `fps and bitrate bounds enforced`() {
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(maxFps = 0, maxBitrateKbps = 4000, displayId = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(maxFps = 61, maxBitrateKbps = 4000, displayId = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(maxFps = 30, maxBitrateKbps = 100, displayId = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(maxFps = 30, maxBitrateKbps = 50_000, displayId = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            StreamConfig(maxFps = 30, maxBitrateKbps = 4000, displayId = -1)
        }
    }

    // --- Encoder.scaledSize (pure JVM-logic part of Encoder) ---

    @Test
    fun `scaled size caps width at 1280 and keeps aspect even`() {
        assertEquals(1280 to 720, Encoder.scaledSize(1920, 1080))
        assertEquals(1280 to 800, Encoder.scaledSize(2560, 1600))
    }

    @Test
    fun `scaled size leaves small displays untouched`() {
        assertEquals(720 to 1280, Encoder.scaledSize(720, 1280))
    }

    @Test
    fun `scaled size handles portrait and degenerate input`() {
        // Cap is width-only per contract; 1080-wide portrait passes through.
        assertEquals(1080 to 2400, Encoder.scaledSize(1080, 2400))
        assertEquals(320 to 240, Encoder.scaledSize(0, 0))
    }

    // --- EncodedFrame + fake sink flow through StreamController ---

    @Test
    fun `encoded frames flow to sink and ring via StreamController`() = runBlocking {
        val source = FakeSource()
        val ring = FrameRing()
        val controller = StreamController(source, ring)
        val sent = mutableListOf<Pair<Boolean, Pair<Long, ByteArray>>>()
        val sink = FrameSink { key, ts, bytes -> sent.add(key to (ts to bytes)) }

        val cfg = StreamConfig(maxFps = 30, maxBitrateKbps = 4000, displayId = 0)
        controller.start(cfg, sink)
        assertEquals(CaptureState.Starting, source.state.value)
        source.emit(EncodedFrame(byteArrayOf(1), keyFrame = true, tsMs = 100))
        source.emit(EncodedFrame(byteArrayOf(2), keyFrame = false, tsMs = 133))

        eventually { assertEquals(2, sent.size) }
        assertEquals(true, sent[0].first)
        assertEquals(100L, sent[0].second.first)
        assertEquals(2, ring.snapshotForLateJoin().size)
        assertTrue(sent[0].second.second.contentEquals(byteArrayOf(1)))

        controller.stop()
        assertEquals(CaptureState.Idle, source.state.value)
        assertTrue(ring.snapshotForLateJoin().isEmpty())
        Unit
    }

    @Test
    fun `sink failure does not stop frame collection`() = runBlocking {
        val source = FakeSource()
        val controller = StreamController(source, FrameRing())
        controller.start(
            StreamConfig(maxFps = 30, maxBitrateKbps = 4000, displayId = 0),
            FrameSink { _, _, _ -> error("ws down") },
        )
        source.emit(EncodedFrame(byteArrayOf(1), keyFrame = true, tsMs = 1))
        source.emit(EncodedFrame(byteArrayOf(2), keyFrame = false, tsMs = 2))
        eventually { assertEquals(2, controller.snapshotForLateJoin().size) }
        Unit
    }

    @Test
    fun `error state carries message`() {
        val st = CaptureState.Error("codec died")
        assertEquals("codec died", st.msg)
    }

    @Test
    fun `encoded frame equality covers data key and ts`() {
        val a = EncodedFrame(byteArrayOf(1, 2), keyFrame = true, tsMs = 5)
        val b = EncodedFrame(byteArrayOf(1, 2), keyFrame = true, tsMs = 5)
        val c = EncodedFrame(byteArrayOf(1, 2), keyFrame = false, tsMs = 5)
        assertEquals(a, b)
        assertTrue(a != c)
    }
}

/** Deterministic fake source for JVM tests — no MediaCodec/projection involved. */
private class FakeSource : CaptureSource {
    private val _frames = MutableSharedFlow<EncodedFrame>(extraBufferCapacity = 16)
    override val frames: MutableSharedFlow<EncodedFrame> = _frames
    override val state = MutableStateFlow<CaptureState>(CaptureState.Idle)
    private var started = false

    override fun start(cfg: StreamConfig) {
        started = true
        state.value = CaptureState.Starting
    }

    override fun stop() {
        state.value = CaptureState.Idle
    }

    suspend fun emit(frame: EncodedFrame) {
        check(started) { "not started" }
        // Wait until StreamController's collector is subscribed, then emit.
        val deadline = System.currentTimeMillis() + 3000
        while (_frames.subscriptionCount.value == 0 && System.currentTimeMillis() < deadline) delay(10)
        _frames.emit(frame)
        delay(50) // let the collector process both frames before assertions
    }
}
