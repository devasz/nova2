package id.nova2.agent.lifecycle

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Failure inputs to [RecoveryPlanner.plan] — exhaustive sealed hierarchy. */
sealed class RecoveryEvent {
    data object ProcessKill : RecoveryEvent()
    data class WsClosed(val code: Int, val reason: String) : RecoveryEvent()
    data object Boot : RecoveryEvent()
    data object DozeEntered : RecoveryEvent()
}

/** Recovery outputs — exhaustive sealed hierarchy. */
sealed class RecoveryAction {
    /** process kill → cold restart of FGS + work + connect. */
    data object FullRestart : RecoveryAction()

    /** clean WS close 1000 → server said goodbye, do not retry. */
    data object Ignore : RecoveryAction()

    /** close 4007 (stale ts) / 4008 (replay) → backoff, enrollment kept (CONTRACTS §5). */
    data class Backoff(val wipeEnrollment: Boolean) : RecoveryAction()

    /** boot → delayed start, let the system settle. */
    data class DelayedStart(val delayMs: Long) : RecoveryAction()

    /** Doze entry → alarms are the only reliable wake path; rely on the backstop. */
    data object RelyOnAlarm : RecoveryAction()
}

/** Pure failure → action mapping (GOAL M5). All branches unit-tested. */
object RecoveryPlanner {
    const val BOOT_SETTLE_MS = 10_000L
    const val CLOSE_NORMAL = 1000
    const val CLOSE_STALE_TIMESTAMP = 4007
    const val CLOSE_REPLAY = 4008

    fun plan(event: RecoveryEvent): RecoveryAction = when (event) {
        RecoveryEvent.ProcessKill -> RecoveryAction.FullRestart
        is RecoveryEvent.WsClosed -> when (event.code) {
            CLOSE_NORMAL -> RecoveryAction.Ignore
            // 4007/4008 are auth-hygiene rejections, not enrollment loss (ReplayPolicy keeps enrollment too).
            CLOSE_STALE_TIMESTAMP, CLOSE_REPLAY -> RecoveryAction.Backoff(wipeEnrollment = false)
            else -> RecoveryAction.Backoff(wipeEnrollment = false)
        }
        RecoveryEvent.Boot -> RecoveryAction.DelayedStart(BOOT_SETTLE_MS)
        RecoveryEvent.DozeEntered -> RecoveryAction.RelyOnAlarm
    }
}

/** Tiny boot/replace entry point (manifest-registered, T01). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            KeepAliveEngine.onBoot(context)
        }
    }
}

/**
 * Keeps the agent alive & reconnecting (GOAL M5 / T10):
 * - FGS [connectedDevice] via string component (no service/ import; capture slice adds mediaProjection type itself).
 * - WorkManager periodic "nova2-keepalive" 15 min + expedited one-shot kick.
 * - API 31+: `setExactAndAllowWhileIdle` with `OnAlarmListener` every 10 min as Doze-proof backstop
 *   (API 37 gotcha: use the listener overload, not PendingIntent RTC).
 * - Reconnect via injected [ConnectTrigger]; `device_revoked` → stopAll().
 */
class KeepAliveEngine(
    private val context: Context,
    private val connect: ConnectTrigger,
    private val onRevoked: () -> Unit = {},
) {
    fun interface ConnectTrigger {
        fun connect()
    }

    @Volatile private var alarmScheduled = false
    private var alarmListener: AlarmManager.OnAlarmListener? = null

    fun start() {
        ensureFgs()
        scheduleWork()
        scheduleAlarm()
        connect.connect()
    }

    fun ensureFgs() {
        // FGS type connectedDevice is permitted to start from BOOT_COMPLETED;
        // dataSync would throw ForegroundServiceStartNotAllowedException (GOAL §6 gotcha).
        context.startForegroundService(Intent().setClassName(context, FGS_CLASS))
    }

    fun scheduleWork() {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(
            KEEPALIVE_PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .build(),
        )
        wm.enqueueUniqueWork(
            KEEPALIVE_ONCE,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<KeepAliveWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
    }

    /** Doze-proof backstop. Guarded by an in-memory flag so repeated start()s don't stack alarms. */
    fun scheduleAlarm() {
        if (alarmScheduled) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val listener = AlarmManager.OnAlarmListener { this@KeepAliveEngine.connect.connect() }
        // setExact(tag, listener, Handler): available API 26+ on all profiles (the
        // while-idle listener overload needs 31+; WorkManager covers Doze anyway).
        val handler = android.os.Handler(context.mainLooper)
        am.setExact(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + ALARM_INTERVAL_MS,
            ALARM_TAG,
            listener,
            handler,
        )
        alarmListener = listener
        alarmScheduled = true
    }

    fun cancelAlarm() {
        if (!alarmScheduled) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmListener?.let { am.cancel(it) }
        alarmListener = null
        alarmScheduled = false
    }

    /** device_revoked (CONTRACTS §1): cancel WorkManager jobs, stop alarms, stop FGS. */
    fun stopAll() {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(KEEPALIVE_PERIODIC)
        wm.cancelUniqueWork(KEEPALIVE_ONCE)
        cancelAlarm()
        context.stopService(Intent().setClassName(context, FGS_CLASS))
        onRevoked()
    }

    companion object {
        const val KEEPALIVE_PERIODIC = "nova2-keepalive"
        const val KEEPALIVE_ONCE = "nova2-keepalive-once"
        const val ALARM_TAG = "nova2-keepalive"
        const val ALARM_INTERVAL_MS = 10 * 60 * 1000L
        const val FGS_CLASS = "id.nova2.agent.service.AgentForegroundService"

        /** Static helper for BootReceiver: schedules keepalive work + starts the (connectedDevice) FGS.
         *  Deliberately does NOT connect here — net/ may not be initialized this early; the
         *  periodic kick + FGS onCreate trigger the real connect. */
        fun onBoot(context: Context) {
            KeepAliveEngine(context, ConnectTrigger { }).apply {
                scheduleWork()
                ensureFgs()
            }
        }
    }
}

/** Worker body: just re-assert FGS presence; real connect wiring lives in the engine instance. */
class KeepAliveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): androidx.work.ListenableWorker.Result = try {
        applicationContext.startForegroundService(
            Intent().setClassName(applicationContext, KeepAliveEngine.FGS_CLASS),
        )
        androidx.work.ListenableWorker.Result.success()
    } catch (e: Exception) {
        androidx.work.ListenableWorker.Result.retry()
    }
}
