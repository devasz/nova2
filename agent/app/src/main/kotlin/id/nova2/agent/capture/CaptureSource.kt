package id.nova2.agent.capture

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Capture parameters, mirrors `stream.start` payload `p` in CONTRACTS.md §1. */
data class StreamConfig(
    val codec: String = "h264",
    val maxFps: Int,
    val maxBitrateKbps: Int,
    val displayId: Int,
) {
    init {
        require(codec == "h264") { "unsupported codec: $codec" }
        require(maxFps in 1..60) { "maxFps out of range: $maxFps" }
        require(maxBitrateKbps in 200..40_000) { "maxBitrateKbps out of range: $maxBitrateKbps" }
        require(displayId >= 0) { "displayId must be >= 0" }
    }
}

/** One encoded H.264 access unit (annexb). [data] is sent as `stream.frame.b` (≤4 MiB). */
class EncodedFrame(val data: ByteArray, val keyFrame: Boolean, val tsMs: Long) {
    override fun equals(other: Any?): Boolean =
        other is EncodedFrame && data.contentEquals(other.data) && keyFrame == other.keyFrame && tsMs == other.tsMs

    override fun hashCode(): Int = 31 * data.contentHashCode() + 31 * keyFrame.hashCode() + tsMs.hashCode()
}

sealed class CaptureState {
    data object Idle : CaptureState()
    data object Starting : CaptureState()
    data object Running : CaptureState()
    data object Stopped : CaptureState()
    data class Error(val msg: String) : CaptureState()
}

/** Minimal outbound hook for encoded frames; the service slice wires this to WsGateway later. */
fun interface FrameSink {
    fun sendFrame(key: Boolean, ts: Long, bytes: ByteArray)
}

interface CaptureSource {
    fun start(cfg: StreamConfig)
    fun stop()
    val frames: SharedFlow<EncodedFrame>
    val state: StateFlow<CaptureState>
}
