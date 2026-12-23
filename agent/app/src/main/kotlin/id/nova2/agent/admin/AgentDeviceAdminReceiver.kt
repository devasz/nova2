package id.nova2.agent.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

class AgentDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {}
}
