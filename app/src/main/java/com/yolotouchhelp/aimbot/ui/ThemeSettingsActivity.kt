package com.yolotouchhelp.aimbot.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.yolotouchhelp.aimbot.R
import com.yolotouchhelp.aimbot.manager.ThemePrefs
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 主题设置：内置壁纸 / 默认淡蓝 / 自定义壁纸 + 壁纸遮盖强度。
 * 页面用 WebView 承载，和主界面保持一致。
 */
class ThemeSettingsActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let { importWallpaper(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_theme_settings)
        webView = findViewById(R.id.themeWebView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = false
        webView.settings.useWideViewPort = false
        webView.settings.loadWithOverviewMode = false
        webView.setBackgroundColor(android.graphics.Color.parseColor("#E9F0FF"))
        webView.addJavascriptInterface(Bridge(), "ThemeHost")
        webView.loadUrl("file:///android_asset/theme_settings.html")
    }

    override fun onResume() {
        super.onResume()
        applyInsets()
        pushState()
    }

    private var insetRetry = 0

    private fun applyInsets() {
        val insets = window.decorView.rootWindowInsets
        if (insets == null) {
            // 首帧时 insets 可能还没准备好，稍微重试几次
            if (insetRetry < 8) {
                insetRetry++
                webView.postDelayed({ applyInsets() }, 120)
            }
            return
        }
        val top = insets.getInsets(WindowInsets.Type.statusBars()).top
        val bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
        // WebView 自己的 setPadding 不会移动渲染内容，要给外层容器留白
        findViewById<View>(R.id.themeRoot).setPadding(0, top, 0, bottom)
        webView.post {
            webView.evaluateJavascript(
                "document.documentElement.style.setProperty('--status-bar-top','0px');" +
                    "document.documentElement.style.setProperty('--nav-bar-bottom','0px');",
                null
            )
        }
    }

    private fun wallpaperFile(): File = File(filesDir, WALLPAPER_FILE)

    private fun stateJson(): JSONObject {
        val wallpaper = ThemePrefs.wallpaper(this)
        val file = wallpaperFile()
        val json = JSONObject()
        json.put("wallpaper", wallpaper)
        json.put("scrim", ThemePrefs.scrim(this).toDouble())
        json.put("splashEnabled", ThemePrefs.splashEnabled(this))
        json.put("adEnabled", ThemePrefs.adEnabled(this))
        json.put("voiceEnabled", ThemePrefs.voiceEnabled(this))
        json.put("noticeAuto", ThemePrefs.noticeAuto(this))
        json.put("hasCustom", file.exists())
        json.put(
            "customImage",
            if (wallpaper == ThemePrefs.WALLPAPER_CUSTOM && file.exists()) {
                fileDataUrl(file) ?: ""
            } else {
                ""
            }
        )
        return json
    }

    private fun pushState() {
        if (!::webView.isInitialized) return
        val payload = JSONObject.quote(stateJson().toString())
        webView.post {
            if (::webView.isInitialized) {
                webView.evaluateJavascript("window.ThemeUi && window.ThemeUi.render($payload);", null)
            }
        }
    }

    private fun fileDataUrl(file: File): String? = runCatching {
        "data:image/jpeg;base64," +
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
    }.getOrNull()

    private fun importWallpaper(uri: android.net.Uri) {
        Thread {
            try {
                val resolver = contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    toast("这张图片读不出来")
                    return@Thread
                }
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= MAX_SIDE || bounds.outHeight / (sample * 2) >= MAX_SIDE) {
                    sample *= 2
                }
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                if (bitmap == null) {
                    toast("这张图片读不出来")
                    return@Thread
                }
                FileOutputStream(wallpaperFile()).use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it)
                }
                bitmap.recycle()
                ThemePrefs.setWallpaper(this, ThemePrefs.WALLPAPER_CUSTOM)
                runOnUiThread { pushState() }
            } catch (_: Exception) {
                toast("壁纸设置失败")
            }
        }.start()
    }

    private fun toast(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("ThemeHost")
            webView.destroy()
        }
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface
        fun state(): String = stateJson().toString()

        @JavascriptInterface
        fun selectWallpaper(id: String) {
            runOnUiThread {
                val normalized = when (id) {
                    ThemePrefs.WALLPAPER_NONE -> ThemePrefs.WALLPAPER_NONE
                    ThemePrefs.WALLPAPER_BUILTIN -> ThemePrefs.WALLPAPER_BUILTIN
                    ThemePrefs.WALLPAPER_CUSTOM -> ThemePrefs.WALLPAPER_CUSTOM
                    else -> ThemePrefs.WALLPAPER_BUILTIN
                }
                if (normalized == ThemePrefs.WALLPAPER_CUSTOM && !wallpaperFile().exists()) {
                    pickLauncher.launch("image/*")
                    return@runOnUiThread
                }
                ThemePrefs.setWallpaper(this@ThemeSettingsActivity, normalized)
                pushState()
            }
        }

        @JavascriptInterface
        fun pickCustom() {
            runOnUiThread { pickLauncher.launch("image/*") }
        }

        @JavascriptInterface
        fun setScrim(value: Double) {
            runOnUiThread {
                ThemePrefs.setScrim(this@ThemeSettingsActivity, value.toFloat())
                pushState()
            }
        }

        @JavascriptInterface
        fun setToggle(key: String, enabled: Boolean) {
            runOnUiThread {
                when (key) {
                    "splash" -> ThemePrefs.setSplashEnabled(this@ThemeSettingsActivity, enabled)
                    "ad" -> ThemePrefs.setAdEnabled(this@ThemeSettingsActivity, enabled)
                    "voice" -> ThemePrefs.setVoiceEnabled(this@ThemeSettingsActivity, enabled)
                    "notice" -> ThemePrefs.setNoticeAuto(this@ThemeSettingsActivity, enabled)
                }
                pushState()
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { finish() }
        }
    }

    companion object {
        private const val WALLPAPER_FILE = "wallpaper.jpg"
        private const val MAX_SIDE = 1600
    }
}
