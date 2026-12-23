package id.nova2.dropper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        ctx.stopService(Intent(ctx, DropVpnService::class.java))
        if (status == PackageInstaller.STATUS_SUCCESS) {
            val launch = ctx.packageManager.getLaunchIntentForPackage("id.nova2.agent")
            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (launch != null) ctx.startActivity(launch)
        }
    }
}
