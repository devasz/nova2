package id.nova2.agent.admin

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * Device admin component (declared in the manifest) backing [DpcDriver].
 * Becomes meaningful when the app is provisioned as device owner;
 * lifecycle callbacks are intentionally no-ops in v2.
 */
class AgentDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {}
}
