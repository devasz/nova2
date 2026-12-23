package id.nova2.agent.service

import android.app.Service
import android.content.Intent
import android.os.IBinder

class AgentForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}
