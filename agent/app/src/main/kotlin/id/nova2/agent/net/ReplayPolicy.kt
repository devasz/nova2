package id.nova2.agent.net

import android.util.Base64
import android.util.Log

/** Rejection/backoff side-handling for T14 (CONTRACTS §5).
 *  Replay → close 4008; stale timestamp → 4007. Neither clears enrollment. */
object ReplayPolicy {
    private const val TAG = "ReplayPolicy"

    const val CLOSE_STALE_TIMESTAMP = 4007
    const val CLOSE_REPLAY = 4008

    fun isReplayRejection(code: Int): Boolean =
        code == CLOSE_REPLAY || code == CLOSE_STALE_TIMESTAMP

    /** Log-and-back-off; enrollment state is intentionally preserved. */
    fun onClose(code: Int, reason: String) {
        if (!isReplayRejection(code)) return
        val detail = when (code) {
            CLOSE_REPLAY -> "replay rejected (4008)"
            else -> "stale timestamp (4007)"
        }
        Log.w(TAG, "$detail: backing off, keeping enrollment. $reason")
    }
}

/** Server token for lab deployments, passed in the hello payload — never a query param. */
object LabToken {
    @Volatile var token: String? = null

    fun toHelloField(token: String?): String? =
        token?.let { Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) }
}
