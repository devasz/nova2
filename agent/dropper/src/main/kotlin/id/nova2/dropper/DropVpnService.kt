package id.nova2.dropper

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor

/** R9: black-hole VPN (10.99.0.1/32, route 0.0.0.0/0, tun fd never read) during install. */
class DropVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (tun == null) {
            try {
                val b = Builder().setSession("nova2")
                b.addAddress("10.99.0.1", 32)
                b.addRoute("0.0.0.0", 0)
                b.setMtu(1500)
                tun = b.establish()
            } catch (_: Throwable) {
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            tun?.close()
        } catch (_: Throwable) {
        }
        tun = null
        super.onDestroy()
    }
}
