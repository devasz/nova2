package id.nova2.dropper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/** R9: handles PackageInstaller session status broadcasts. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
                }
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirm != null) ctx.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                ctx.stopService(Intent(ctx, DropVpnService::class.java))
                val launch = ctx.packageManager.getLaunchIntentForPackage("id.nova2.agent")
                launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launch != null) ctx.startActivity(launch)
            }
            else -> {
                android.util.Log.w("dropper", "install status=$status msg=" + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
                ctx.stopService(Intent(ctx, DropVpnService::class.java))
            }
        }
    }
}
