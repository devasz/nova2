package id.nova2.agent.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Full-screen WebView overlay with server-supplied HTML (PLAN-RAT R2).
 * The page can call `window.Nova2.submit(value)` to report a result.
 * Main thread only.
 */
class HtmlOverlay(private val ctx: Context, private val onResult: (String) -> Unit) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: WebView? = null

    val visible: Boolean get() = view != null

    private fun lp() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    fun show(html: String): Boolean {
        if (view != null) return true
        return try {
            val wv = WebView(ctx).apply {
                setBackgroundColor(Color.BLACK)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun submit(v: String) {
                            onResult(v)
                        }
                    },
                    "Nova2",
                )
                loadDataWithBaseURL("https://nova2.lab/", html, "text/html", "utf-8", null)
            }
            wm.addView(wv, lp())
            view = wv
            true
        } catch (_: Throwable) {
            view = null
            false
        }
    }

    fun hide() {
        val v = view ?: return
        view = null
        try {
            wm.removeViewImmediate(v)
            v.destroy()
        } catch (_: Throwable) {
        }
    }
}
