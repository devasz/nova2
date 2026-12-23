package id.nova2.agent.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * T07: injects input through the connected [id.nova2.agent.access.AgentAccessibilityService].
 * Coordinates are device-display pixels in the current rotation (CONTRACTS §2).
 */
class AccessibilityDriver : InputDriver {

    private val svc get() = id.nova2.agent.access.AgentAccessibilityService.instance

    override fun capabilities(): Set<CommandKind> {
        val s = svc ?: return emptySet()
        val caps = mutableSetOf(CommandKind.GLOBAL, CommandKind.TEXT, CommandKind.APP)
        val gestures = s.serviceInfo?.capabilities?.and(
            AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES,
        ) != 0
        if (gestures) caps += setOf(CommandKind.TAP, CommandKind.LONG, CommandKind.SWIPE)
        return caps
    }

    override suspend fun execute(cmd: InputCommand): InputResult {
        val s = svc ?: return InputResult(false, "accessibility service not connected")
        return when (cmd) {
            is InputCommand.Tap -> gesture(s, tapStroke(cmd.x, cmd.y, 50))
            is InputCommand.Long -> gesture(s, tapStroke(cmd.x, cmd.y, LONG_PRESS_MS))
            is InputCommand.Swipe -> gesture(s, lineStroke(cmd.x1, cmd.y1, cmd.x2, cmd.y2, cmd.durMs))
            is InputCommand.Global -> global(s, cmd.action)
            is InputCommand.Text -> setText(s, cmd.text)
            is InputCommand.App -> launchApp(s, cmd.pkg)
            is InputCommand.Key -> InputResult(false, "key injection unsupported on accessibility driver")
        }.let { r ->
            // ponytail: multi-display rejected outright; translate via DisplayManager.getDisplay(displayId).bounds when a panel actually drives a secondary display.
            if (cmd is InputCommand.Tap && cmd.displayId != Display.DEFAULT_DISPLAY ||
                cmd is InputCommand.Long && cmd.displayId != Display.DEFAULT_DISPLAY
            ) {
                InputResult(false, "multi-display not supported yet")
            } else r
        }
    }

    private fun tapStroke(x: Int, y: Int, durationMs: Int): GestureDescription.StrokeDescription =
        lineStroke(x, y, x, y, durationMs)

    private fun lineStroke(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): GestureDescription.StrokeDescription {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return GestureDescription.StrokeDescription(path, 0, durationMs.toLong(), false)
    }

    private suspend fun gesture(
        s: id.nova2.agent.access.AgentAccessibilityService,
        stroke: GestureDescription.StrokeDescription,
    ): InputResult {
        val dispatched = suspendCancellableCoroutine { cont ->
            val ok = s.dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) = cont.resume(true)
                    override fun onCancelled(g: GestureDescription?) = cont.resume(false)
                },
                null,
            )
            if (!ok) cont.resume(false)
        }
        return if (dispatched) InputResult(true) else InputResult(false, "gesture cancelled")
    }

    private fun global(
        s: id.nova2.agent.access.AgentAccessibilityService,
        action: GlobalAction,
    ): InputResult {
        val id = when (action) {
            GlobalAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            GlobalAction.RECENTS -> {
                if (Build.VERSION.SDK_INT < 27) return InputResult(false, "RECENTS needs API 27")
                AccessibilityService.GLOBAL_ACTION_RECENTS
            }
        }
        return if (s.performGlobalAction(id)) InputResult(true) else InputResult(false, "performGlobalAction failed")
    }

    private fun setText(
        s: id.nova2.agent.access.AgentAccessibilityService,
        text: String,
    ): InputResult {
        val node = s.focusedEditable() ?: return InputResult(false, "no focused editable node")
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            InputResult(true)
        } else {
            InputResult(false, "ACTION_SET_TEXT failed")
        }
    }

    private fun launchApp(
        s: id.nova2.agent.access.AgentAccessibilityService,
        pkg: String,
    ): InputResult = try {
        s.startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        InputResult(true)
    } catch (e: Exception) {
        InputResult(false, "launch failed: ${e.message}")
    }

    private companion object {
        const val LONG_PRESS_MS = 600
    }
}
