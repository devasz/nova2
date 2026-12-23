package id.nova2.agent.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * T05: synchronous MediaCodec H.264 encoder driven from a dedicated handler thread.
 *
 * Input is an encoder-created surface ([inputSurface]) handed to the VirtualDisplay — the
 * simplest correct path: the compositor produces frames directly into the codec, no ImageReader
 * or manual YUV plumbing. Output is drained with [MediaCodec.dequeueOutputBuffer]; buffers with
 * [MediaCodec.BUFFER_FLAG_KEY_FRAME] map to `EncodedFrame.keyFrame = true`.
 *
 * The MediaFormat produced at configure time (SPS/PPS) is emitted as a key-frame
 * [EncodedFrame] (codec "config" csd) so [FrameRing] can prepend it for late joiners.
 */
class Encoder(
    val config: StreamConfig,
    size: Pair<Int, Int>,
    private val dpi: Int,
) {
    private val width = size.first
    private val height = size.second

    private val _frames = MutableSharedFlow<EncodedFrame>(
        extraBufferCapacity = 32,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<EncodedFrame> = _frames

    private val _state = MutableStateFlow<CaptureState>(CaptureState.Idle)
    val state: StateFlow<CaptureState> = _state

    var inputSurface: Surface? = null
        private set

    private var codec: MediaCodec? = null
    private var format: MediaFormat? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val running = AtomicBoolean(false)
    private val baseTs = AtomicLong(System.currentTimeMillis())

    /** Suspend input feeding (content visibility off) — checked by the drain loop. */
    @Volatile
    var paused: Boolean = false
        private set

    fun setPaused(p: Boolean) {
        paused = p
    }

    fun start() {
        check(!running.get()) { "encoder already started" }
        _state.value = CaptureState.Starting
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, config.maxBitrateKbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.maxFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_S)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        this.codec = codec
        this.format = format
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        inputSurface = surface
        codec.start()

        val t = HandlerThread("nova2-encoder").also { it.start() }
        thread = t
        handler = Handler(t.looper)
        running.set(true)
        baseTs.set(System.currentTimeMillis())
        handler?.post { drainLoop() }
        _state.value = CaptureState.Running
    }

    /** Repeated drain while [running]; exits on stop or codec error. */
    private fun drainLoop() {
        val codec = this.codec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                if (paused) {
                    Thread.sleep(PAUSE_POLL_MS)
                    continue
                }
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // CSD (SPS/PPS) arrives as the new output format; emit as config keyframe.
                        val fmt = codec.outputFormat
                        val csd = csdBytes(fmt)
                        if (csd != null) {
                            _frames.tryEmit(EncodedFrame(csd, keyFrame = true, tsMs = now()))
                        }
                    }
                    outIndex >= 0 -> {
                        val buf = codec.getOutputBuffer(outIndex) ?: continue
                        val size = bufferInfo.size
                        if (size > 0) {
                            val out = ByteArray(size)
                            buf.position(bufferInfo.offset)
                            buf.limit(bufferInfo.offset + size)
                            buf.get(out)
                            val key = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            _frames.tryEmit(EncodedFrame(out, key, now()))
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                    // INFO_TRY_AGAIN_LATER: just loop; dequeue already waited TIMEOUT_US.
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    Log.e(TAG, "encoder drain failed", t)
                    running.set(false)
                    _state.value = CaptureState.Error(t.message ?: "encoder failed")
                }
            }
        }
    }

    /** Stops the codec and its thread; safe to call from any thread, idempotent. */
    fun stop() {
        if (!running.compareAndSet(true, false)) {
            releaseCodec()
            return
        }
        handler?.looper?.quitSafely()
        try {
            codec?.stop()
        } catch (t: IllegalStateException) {
            Log.w(TAG, "codec.stop: ${t.message}")
        }
        releaseCodec()
        _state.value = CaptureState.Stopped
    }

    private fun releaseCodec() {
        try {
            codec?.release()
        } catch (_: Exception) {}
        codec = null
        inputSurface?.release()
        inputSurface = null
        format = null
        handler = null
        thread = null
    }

    private fun now(): Long = System.currentTimeMillis()

    private fun csdBytes(fmt: MediaFormat): ByteArray? {
        val sps = fmt.getByteBuffer("csd-0") ?: return null
        val pps = fmt.getByteBuffer("csd-1") ?: return null
        val out = ByteArray(sps.remaining() + pps.remaining())
        sps.get(out, 0, sps.remaining())
        pps.get(out, sps.remaining(), pps.remaining())
        return out
    }

    companion object {
        /** Encoder input is capped at this width; height scales proportionally. */
        const val MAX_WIDTH = 1280
        private const val I_FRAME_INTERVAL_S = 2
        private const val TIMEOUT_US = 10_000L
        private const val PAUSE_POLL_MS = 50L
        private const val TAG = "nova2.encoder"

        /** Scaled 720p-ish dimensions: cap width at [MAX_WIDTH], keep aspect, even-aligned (H.264). */
        fun scaledSize(w: Int, h: Int): Pair<Int, Int> {
            if (w <= 0 || h <= 0) return 320 to 240
            val scale = minOf(1f, MAX_WIDTH.toFloat() / w)
            var ow = (w * scale).toInt().coerceAtLeast(2)
            var oh = (h * scale).toInt().coerceAtLeast(2)
            ow -= ow % 2
            oh -= oh % 2
            return ow to oh
        }
    }
}
