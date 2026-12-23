package id.nova2.agent.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * T04: screen capture backed by a [MediaProjection].
 *
 * A MediaProjection token is single-use: one token drives exactly one capture session.
 * The caller (service slice) obtains it from the foreground activity's `createScreenCaptureIntent()`
 * result and hands the resulting [android.content.Intent] + resultCode in here; a NEW token must be
 * requested from the user for every subsequent session — a reused token throws
 * `SecurityException` / invokes the projection callback's `onStop()` immediately.
 *
 * Per targetSdk 36 (API 35+): [MediaProjection.registerCallback] MUST be called BEFORE
 * [MediaProjection.createVirtualDisplay]. `onCapturedContentResize` recreates the virtual display
 * and reconfigures the encoder at the new size; `onCapturedContentVisibility` pauses/resumes encoder
 * input; `onStop` tears everything down and emits [CaptureState.Stopped].
 *
 * Assumes a valid, consented [MediaProjection] is passed in; permission UX lives elsewhere.
 */
class MediaProjectionCapture(
    context: Context,
    private val projection: MediaProjection,
    /** Real display metrics, used to scale the encoder input (capped at 1280 wide). */
    private val displayWidth: Int,
    private val displayHeight: Int,
    private val displayDpi: Int,
) : CaptureSource {

    private val appContext = context.applicationContext

    private val _frames = MutableSharedFlow<EncodedFrame>(
        extraBufferCapacity = 16,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    override val frames: SharedFlow<EncodedFrame> = _frames

    private val _state = MutableStateFlow<CaptureState>(CaptureState.Idle)
    override val state: StateFlow<CaptureState> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var encoder: Encoder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var stopped = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onCapturedContentResize(width: Int, height: Int) {
            resize(width, height)
        }

        override fun onCapturedContentVisibilityChanged(visible: Boolean) {
            encoder?.setPaused(!visible)
        }

        override fun onStop() {
            stop()
        }
    }

    override fun start(cfg: StreamConfig) {
        if (_state.value is CaptureState.Running || _state.value is CaptureState.Starting) {
            Log.w(TAG, "start() while ${_state.value}; ignored")
            return
        }
        _state.value = CaptureState.Starting
        stopped = false
        try {
            // targetSdk 36 gotcha: callback registration must precede createVirtualDisplay(),
            // otherwise the token can be revoked before the display is attached.
            projection.registerCallback(projectionCallback, HandlerHolder.handler)
            val enc = Encoder(cfg, Encoder.scaledSize(displayWidth, displayHeight), displayDpi)
            encoder = enc
            virtualDisplay = projection.createVirtualDisplay(
                "nova2-capture",
                displayWidth, displayHeight, displayDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                enc.inputSurface, null, HandlerHolder.handler,
            )
            enc.start()
            _state.value = CaptureState.Running
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            cleanup()
            _state.value = CaptureState.Error(t.message ?: "start failed")
        }
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        cleanup()
        _state.value = CaptureState.Stopped
    }

    /** Content resized: simple correct path — stop encoder + display, rebuild at the new size. */
    // ponytail: full in-place reconfigure (setVideoSize on same surface) is fiddly and codec-dependent;
    // stop/recreate is the documented simple path. Upgrade if resize latency ever matters.
    private fun resize(width: Int, height: Int) {
        val enc = encoder ?: return
        val cfg = enc.config
        try {
            enc.stop()
            virtualDisplay?.release()
            val newEnc = Encoder(cfg, Encoder.scaledSize(width, height), displayDpi)
            encoder = newEnc
            virtualDisplay = projection.createVirtualDisplay(
                "nova2-capture",
                width, height, displayDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newEnc.inputSurface, null, HandlerHolder.handler,
            )
            newEnc.start()
        } catch (t: Throwable) {
            Log.e(TAG, "resize failed", t)
            cleanup()
            _state.value = CaptureState.Error(t.message ?: "resize failed")
        }
    }

    private fun cleanup() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null
        encoder?.let { enc ->
            // encoder.stop() can block on the codec; get off the caller thread.
            scope.launch { enc.stop() }
        }
        encoder = null
        try {
            projection.stop()
        } catch (_: Exception) {}
    }

    private companion object {
        const val TAG = "nova2.capture"
    }
}

/** Single handler thread for projection callbacks and virtual display events. */
private object HandlerHolder {
    val handler by lazy {
        val t = android.os.HandlerThread("nova2-capture-cb")
        t.start()
        android.os.Handler(t.looper)
    }
}
