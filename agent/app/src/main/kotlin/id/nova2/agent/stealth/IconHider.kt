package id.nova2.agent.stealth

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Hide / show the launcher entry by toggling the `<activity-alias>` LauncherEntry
 * (manifest). MainActivity itself stays enabled so `am start` still works.
 */
object IconHider {

    // The alias class name is namespace-based (id.nova2.agent.LauncherEntry) even for
    // the .debug applicationId (observed: id.nova2.agent.debug/id.nova2.agent.LauncherEntry).
    private fun alias(ctx: Context) = ComponentName(ctx.packageName, "id.nova2.agent.LauncherEntry")

    fun setHidden(ctx: Context, hidden: Boolean): Boolean = try {
        ctx.packageManager.setComponentEnabledSetting(
            alias(ctx),
            if (hidden) PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            else PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        true
    } catch (t: Throwable) {
        android.util.Log.w("nova2.svc", "hide_icon fail: $t")
        false
    }

    fun isHidden(ctx: Context): Boolean = try {
        ctx.packageManager.getComponentEnabledSetting(alias(ctx)) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (_: Throwable) {
        false
    }
}
