package id.nova2.agent.input

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import id.nova2.agent.admin.AgentDeviceAdminReceiver

/**
 * T08: input through DevicePolicyManager. Only when the app is device owner;
 * otherwise self-disables. Honest scope: APP launch only (global back/home
 * have no DPC API), plus [lockNow] exposed for future use.
 */
class DpcDriver(context: Context) : InputDriver {

    private val appContext = context.applicationContext
    private val dpm = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(appContext, AgentDeviceAdminReceiver::class.java)
    private val isOwner = dpm?.isDeviceOwnerApp(appContext.packageName) == true

    override fun capabilities(): Set<CommandKind> =
        if (isOwner) setOf(CommandKind.APP) else emptySet()

    override suspend fun execute(cmd: InputCommand): InputResult = when {
        cmd is InputCommand.App && isOwner -> launch(cmd.pkg)
        else -> InputResult(false, "no capable driver")
    }

    private fun launch(pkg: String): InputResult = try {
        appContext.startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        InputResult(true)
    } catch (e: Exception) {
        InputResult(false, "launch failed: ${e.message}")
    }

    /** Screen lock, device-owner only. Kept for future remote-lock command. */
    fun lockNow() {
        if (isOwner) dpm?.lockNow()
    }
}
