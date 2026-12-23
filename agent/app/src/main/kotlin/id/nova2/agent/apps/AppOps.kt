package id.nova2.agent.apps

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.upokecenter.cbor.CBORObject
import java.io.ByteArrayOutputStream

/** PLAN-RAT R4 app management. */
object AppOps {

    fun list(ctx: Context): CBORObject {
        val pm = ctx.packageManager
        val apps = try { pm.getInstalledApplications(0) } catch (_: Throwable) { emptyList<ApplicationInfo>() }
        val arr = CBORObject.NewArray()
        for (ai in apps.take(600)) {
            val m = CBORObject.NewMap()
            m.set("pkg", CBORObject.FromObject(ai.packageName))
            m.set("label", CBORObject.FromObject(runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault("")))
            m.set("version", CBORObject.FromObject(runCatching { pm.getPackageInfo(ai.packageName, 0).versionName ?: "" }.getOrDefault("")))
            m.set("system", CBORObject.FromObject((ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0))
            arr.Add(m)
        }
        return CBORObject.NewMap().also {
            it.set("ok", CBORObject.FromObject(true))
            it.set("apps", arr)
        }
    }

    fun icon(ctx: Context, pkg: String): CBORObject {
        val pm = ctx.packageManager
        val d = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
            ?: return CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(false)) }
        val bmp = when (d) {
            is android.graphics.drawable.BitmapDrawable -> d.bitmap
            else -> {
                val b = android.graphics.Bitmap.createBitmap(128, 128, android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(b)
                d.setBounds(0, 0, 128, 128)
                d.draw(c)
                b
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        return CBORObject.NewMap().also {
            it.set("ok", CBORObject.FromObject(true))
            it.set("data", CBORObject.FromObject(out.toByteArray()))
        }
    }

    fun uninstall(ctx: Context, pkg: String): CBORObject {
        return try {
            val i = android.content.Intent(android.content.Intent.ACTION_DELETE, android.net.Uri.parse("package:$pkg"))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            CBORObject.NewMap().also { it.set("ok", CBORObject.FromObject(true)) }
        } catch (t: Throwable) {
            CBORObject.NewMap().also {
                it.set("ok", CBORObject.FromObject(false))
                it.set("err", CBORObject.FromObject(t.message ?: "failed"))
            }
        }
    }
}
