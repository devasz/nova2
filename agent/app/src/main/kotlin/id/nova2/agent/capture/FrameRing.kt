package id.nova2.agent.capture

import java.util.ArrayDeque

/**
 * Ring buffer keeping a decodable chain for late joiners: the most recent SPS/PPS config
 * frame, the most recent IDR, and up to [capacity] delta frames after that IDR. Deltas
 * arriving before any IDR are dropped (undecodable); a new IDR restarts the delta chain.
 *
 * The config frame and IDR are anchor entries and never evicted by capacity pressure —
 * evicting either makes every later delta undecodable. [capacity] bounds delta frames only.
 *
 * Thread-safe via [synchronized].
 */
class FrameRing(private val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val lock = Any()
    private var config: EncodedFrame? = null
    private var idr: EncodedFrame? = null
    private val deltas = ArrayDeque<EncodedFrame>(capacity)

    fun push(frame: EncodedFrame) {
        synchronized(lock) {
            when {
                isConfig(frame) -> config = frame
                frame.keyFrame -> {
                    idr = frame
                    deltas.clear()
                }
                idr != null -> {
                    deltas.addLast(frame)
                    while (deltas.size > capacity) deltas.removeFirst()
                }
                // delta before any IDR: cannot decode, drop
            }
        }
    }

    /** Config frame + IDR + deltas, in decode order — what a late joiner needs first. */
    fun snapshotForLateJoin(): List<EncodedFrame> = synchronized(lock) {
        buildList {
            config?.let(::add)
            idr?.let(::add)
            addAll(deltas)
        }
    }

    fun clear() = synchronized(lock) {
        config = null
        idr = null
        deltas.clear()
    }

    /** Number of delta frames currently retained (anchors excluded). */
    val size: Int get() = synchronized(lock) { deltas.size }

    private fun isConfig(f: EncodedFrame): Boolean =
        f.keyFrame && f.data.size >= 5 &&
            f.data[0] == 0x00.toByte() && f.data[1] == 0x00.toByte() &&
            f.data[2] == 0x00.toByte() && f.data[3] == 0x01.toByte() &&
            (f.data[4].toInt() and 0x1F) == NAL_SPS

    companion object {
        const val DEFAULT_CAPACITY = 8
        private const val NAL_SPS = 7
    }
}
