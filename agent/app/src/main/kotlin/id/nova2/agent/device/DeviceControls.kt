package id.nova2.agent.device

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.upokecenter.cbor.CBORObject
import java.util.Locale

/** PLAN-RAT R6 device control / info commands. */
object DeviceControls {

    fun info(ctx: Context): CBORObject {
        val dm = ctx.resources.displayMetrics
        val m = CBORObject.NewMap()
        m.set("manufacturer", CBORObject.FromObject(Build.MANUFACTURER))
        m.set("model", CBORObject.FromObject(Build.MODEL))
        m.set("device", CBORObject.FromObject(Build.DEVICE))
        m.set("sdk", CBORObject.FromObject(Build.VERSION.SDK_INT))
        m.set("release", CBORObject.FromObject(Build.VERSION.RELEASE))
        m.set("width", CBORObject.FromObject(dm.widthPixels))
        m.set("height", CBORObject.FromObject(dm.heightPixels))
        m.set("density", CBORObject.FromObject(dm.densityDpi))
        m.set("locale", CBORObject.FromObject(Locale.getDefault().toString()))
        m.set("uptimeMs", CBORObject.FromObject(android.os.SystemClock.elapsedRealtime()))
        return m
    }

    fun battery(ctx: Context): CBORObject {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val charging = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
        val m = CBORObject.NewMap()
        m.set("level", CBORObject.FromObject(level))
        m.set("charging", CBORObject.FromObject(charging))
        return m
    }

    fun network(ctx: Context): CBORObject {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = cm.activeNetwork
        val caps = n?.let { cm.getNetworkCapabilities(it) }
        val m = CBORObject.NewMap()
        m.set("connected", CBORObject.FromObject(caps != null))
        m.set("wifi", CBORObject.FromObject(caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true))
        m.set("cellular", CBORObject.FromObject(caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true))
        m.set("vpn", CBORObject.FromObject(caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true))
        return m
    }

    fun lockState(ctx: Context): CBORObject {
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val m = CBORObject.NewMap()
        m.set("keyguardLocked", CBORObject.FromObject(km.isKeyguardLocked))
        m.set("interactive", CBORObject.FromObject(pm.isInteractive))
        return m
    }

    fun volume(ctx: Context): CBORObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val m = CBORObject.NewMap()
        m.set("level", CBORObject.FromObject(am.getStreamVolume(AudioManager.STREAM_MUSIC)))
        m.set("max", CBORObject.FromObject(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)))
        return m
    }

    fun setVolume(ctx: Context, level: Int): CBORObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, level.coerceIn(0, max), 0)
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(true)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed"))
            }
        }
    }

    fun brightness(ctx: Context): CBORObject {
        val v = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 0)
        return CBORObject.NewMap().also { it.set("value", CBORObject.FromObject(v)) }
    }

    fun setBrightness(ctx: Context, v: Int): CBORObject {
        return try {
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, v.coerceIn(0, 255))
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(true)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed"))
            }
        }
    }

    fun setWifi(ctx: Context, on: Boolean): CBORObject {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val ok = wm.setWifiEnabled(on)
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(ok)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed"))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun setBluetooth(ctx: Context, on: Boolean): CBORObject {
        return try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
            val ad = bm.adapter ?: return CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(false)) }
            @Suppress("DEPRECATION")
            val ok = if (on) ad.enable() else ad.disable()
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(ok)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed"))
            }
        }
    }

    @Suppress("DEPRECATION")
    fun wake(ctx: Context): CBORObject {
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "nova2:wake",
            )
            wl.acquire(5000)
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(pm.isInteractive)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(false)) }
        }
    }

    fun lock(ctx: Context): CBORObject {
        return try {
            val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
            dpm.lockNow()
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(true)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed (device admin required)"))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun location(ctx: Context): CBORObject {
        val m = CBORObject.NewMap()
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (loc == null) {
                m.set("ok", CBORObject.FromObject(false))
            } else {
                m.set("ok", CBORObject.FromObject(true))
                m.set("lat", CBORObject.FromObject(loc.latitude))
                m.set("lon", CBORObject.FromObject(loc.longitude))
                m.set("acc", CBORObject.FromObject(loc.accuracy.toDouble()))
                m.set("ts", CBORObject.FromObject(loc.time))
            }
        } catch (t: Throwable) {
            m.set("ok", CBORObject.FromObject(false))
            m.set("err", CBORObject.FromObject(t.message ?: "failed"))
        }
        return m
    }
}
