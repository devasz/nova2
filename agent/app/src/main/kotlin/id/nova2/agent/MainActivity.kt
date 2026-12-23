package id.nova2.agent

import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import id.nova2.agent.net.GatewayState
import id.nova2.agent.service.AgentForegroundService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this)
        val button = Button(this).apply { text = getString(R.string.start_service) }
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(status)
            addView(button)
        }
        setContentView(layout)

        button.setOnClickListener {
            ContextCompat.startForegroundService(
                this, android.content.Intent(this, AgentForegroundService::class.java),
            )
        }

        lifecycleScope.launch {
            ServiceLocator.gateway.state.collect { status.text = it.label() }
        }
    }

    private fun GatewayState.label(): String = when (this) {
        GatewayState.Disconnected -> "Disconnected"
        GatewayState.Connecting -> "Connecting…"
        is GatewayState.Connected -> "Connected"
        GatewayState.Enrolled -> "Waiting for approval"
        is GatewayState.Denied -> "Denied: $reason"
        GatewayState.Revoked -> "Revoked"
    }
}
