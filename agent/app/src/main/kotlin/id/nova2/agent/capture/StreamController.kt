package id.nova2.agent.capture

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Binds a [CaptureSource] to a [FrameRing] and a [FrameSink]: every emitted frame is pushed
 * into the ring (late-join snapshots) and forwarded to the sink (WsGateway, wired by the
 * service slice). Errors surfaced via [CaptureSource.state] are logged; the source stays
 * authoritative for its own state machine.
 */
class StreamController(
    private val source: CaptureSource,
    private val ring: FrameRing = FrameRing(),
) {
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    fun start(cfg: StreamConfig, sink: FrameSink) {
        if (job?.isActive == true) return
        source.start(cfg)
        val s = CoroutineScope(SupervisorJob())
        scope = s
        job = s.launch {
            source.frames.collect { frame ->
                ring.push(frame)
                try {
                    sink.sendFrame(frame.keyFrame, frame.tsMs, frame.data)
                } catch (_: Exception) {
                    // Sink failures (WS down) must not kill frame collection.
                }
            }
        }
        // Surface Error/Stopped states so callers can observe via logs; state itself stays on the source.
        s.launch {
            source.state.collect { st ->
                if (st is CaptureState.Error) android.util.Log.e("nova2.stream", "capture error: ${st.msg}")
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
        source.stop()
        ring.clear()
    }

    /** Frames a newly connected viewer should receive before live deltas. */
    fun snapshotForLateJoin(): List<EncodedFrame> = ring.snapshotForLateJoin()
}
