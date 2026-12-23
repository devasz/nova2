package id.nova2.agent.notify

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.upokecenter.cbor.CBORObject
import id.nova2.agent.ServiceLocator

/**
 * NotificationListenerService (PLAN-RAT R3): forwards posted notifications as
 * `notification.event` frames. Enable via:
 *   adb shell settings put secure enabled_notification_listeners <pkg>/.notify.AgentNotificationListener
 */
class AgentNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            val ex = sbn.notification.extras
            val m = CBORObject.NewMap()
            m.set("pkg", CBORObject.FromObject(sbn.packageName ?: ""))
            m.set("title", CBORObject.FromObject(ex?.getCharSequence("android.title")?.toString() ?: ""))
            m.set("text", CBORObject.FromObject(ex?.getCharSequence("android.text")?.toString() ?: ""))
            m.set("ongoing", CBORObject.FromObject(sbn.isOngoing))
            m.set("ts", CBORObject.FromObject(sbn.postTime))
            ServiceLocator.gateway.send("notification.event", m)
        } catch (_: Throwable) {
        }
    }
}
