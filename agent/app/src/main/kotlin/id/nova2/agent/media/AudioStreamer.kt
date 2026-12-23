package id.nova2.agent.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

/** MIC PCM16/16 kHz mono streaming (PLAN-RAT R5 `audio.start` / `audio.stop`). */
class AudioStreamer(private val onChunk: (ByteArray) -> Unit) {

    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    val active: Boolean get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        val minBuf = AudioRecord.getMinBufferSize(
            16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false
        return try {
            val r = AudioRecord(
                MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 3200),
            )
            r.startRecording()
            rec = r
            running.set(true)
            thread = Thread {
                val buf = ByteArray(1600)
                while (running.get()) {
                    val n = r.read(buf, 0, buf.size)
                    if (n > 0) onChunk(buf.copyOf(n))
                }
            }.also { it.start() }
            true
        } catch (t: Throwable) {
            false
        }
    }

    fun stop() {
        running.set(false)
        try {
            rec?.stop()
            rec?.release()
        } catch (_: Throwable) {
        }
        rec = null
        thread = null
    }
}
