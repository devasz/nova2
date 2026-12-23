package id.nova2.agent.capture

import kotlinx.coroutines.flow.MutableSharedFlow

/** Text typed into a focused field, captured from AccessibilityEvent (PLAN-RAT R3). */
data class TextEvent(val pkg: String?, val text: String, val password: Boolean, val ts: Long)

/** In-process fan-out between AgentAccessibilityService and the FGS gateway. */
object TextBus {
    val events = MutableSharedFlow<TextEvent>(extraBufferCapacity = 64)
    fun emit(e: TextEvent) { events.tryEmit(e) }
}
