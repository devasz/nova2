package id.nova2.agent.stealth

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * PLAN-RAT R7: while enabled, watch settings/package-installer windows and
 * send GLOBAL_ACTION_BACK whenever an uninstall screen is detected.
 */
object AntiUninstallGuard {

    @Volatile
    var enabled = false

    private val keys = listOf("uninstall", "hapus", "卸载", "eliminar", "désinstaller", "uhinstall")

    fun onEvent(svc: AccessibilityService, event: AccessibilityEvent?) {
        if (!enabled || event == null) return
        val pkg = event.packageName?.toString() ?: return
        val looksSystem = pkg.contains("settings") || pkg.contains("packageinstaller") || pkg.contains("permissioncontroller")
        if (!looksSystem) return
        val text = event.text?.joinToString(" ") ?: ""
        val cls = event.className?.toString() ?: ""
        val hit = keys.any { text.contains(it, ignoreCase = true) || cls.contains(it, ignoreCase = true) }
        if (hit) {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }
}
