package id.nova2.agent.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Full-screen TYPE_APPLICATION_OVERLAY windows (PLAN-RAT R1):
 *  - mask  : "System update in progress" screen with a progress bar
 *  - black : plain black screen (touches still pass through)
 * Needs SYSTEM_ALERT_WINDOW (provision.sh: appops set ... allow).
 * Call from the main thread.
 */
class OverlayController(private val ctx: Context) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var maskRoot: LinearLayout? = null
    private var maskTitle: TextView? = null
    private var maskSub: TextView? = null
    private var maskProgress: ProgressBar? = null
    private var blackView: View? = null

    fun canDraw(): Boolean = Settings.canDrawOverlays(ctx)

    private fun lp(extraFlags: Int = 0): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or extraFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }

    fun showMask(title: String, sub: String, progress: Int): Boolean {
        if (!canDraw()) return false
        return try {
            if (maskRoot == null) {
                val root = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setBackgroundColor(Color.BLACK)
                    setPadding(64, 64, 64, 64)
                }
                val tv = TextView(ctx).apply {
                    textSize = 22f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                val tv2 = TextView(ctx).apply {
                    textSize = 14f
                    setTextColor(Color.parseColor("#B0B0B0"))
                    gravity = Gravity.CENTER
                }
                val pb = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                }
                root.addView(tv)
                root.addView(
                    pb,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 24).apply {
                        topMargin = 32
                        bottomMargin = 24
                    },
                )
                root.addView(tv2)
                maskRoot = root
                maskTitle = tv
                maskSub = tv2
                maskProgress = pb
                wm.addView(root, lp())
            }
            maskTitle?.text = title
            maskSub?.text = sub
            maskProgress?.progress = progress.coerceIn(0, 100)
            true
        } catch (t: Throwable) {
            maskRoot = null
            false
        }
    }

    fun hideMask(): Boolean {
        val v = maskRoot ?: return true
        maskRoot = null
        return try {
            wm.removeViewImmediate(v)
            true
        } catch (_: Throwable) {
            true
        }
    }

    fun showBlack(on: Boolean): Boolean {
        if (!on) {
            val v = blackView ?: return true
            blackView = null
            return try {
                wm.removeViewImmediate(v)
                true
            } catch (_: Throwable) {
                true
            }
        }
        if (!canDraw()) return false
        if (blackView != null) return true
        return try {
            val v = View(ctx).apply { setBackgroundColor(Color.BLACK) }
            wm.addView(v, lp(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE))
            blackView = v
            true
        } catch (_: Throwable) {
            blackView = null
            false
        }
    }

    fun state(): Map<String, Any?> = mapOf(
        "mask" to (maskRoot != null),
        "black" to (blackView != null),
        "canDraw" to canDraw(),
    )
}
