package com.yolotouchhelp.aimbot.ui

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import com.yolotouchhelp.aimbot.R
import com.yolotouchhelp.aimbot.inference.JniCallBack
import com.yolotouchhelp.aimbot.manager.ConfigManager
import com.yolotouchhelp.aimbot.manager.ThemePrefs
import com.yolotouchhelp.aimbot.service.FloatService
import com.yolotouchhelp.aimbot.util.ProjectionHolder
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    enum class YoloTouchHelpState { STANDBY, RUNNING, INFERENCING }
    private data class HtmlDialogHandle(val dialog: AlertDialog, val webView: WebView)

    data class ModelInfo(
        val filename: String,
        val displayName: String,
        val precision: String,
        val inputSize: Int,
        val outputSize: Int,
        val description: String,
        val classes: Map<Int, String> = emptyMap(),
        val sourcePath: String? = null
    )

    companion object {
        private const val USER_MODELS_FILE = "user_models.json"
        private const val IMPORTED_MODELS_DIR = "imported_models"

        /** 启动序列（启动页 + 广告）的起点；旋转重建时沿用，从启动器重新打开时重置。 */
        private var sequenceStartAt = 0L

        /** 自定义壁纸存在应用内部，重启后直接复用；删掉文件即恢复默认背景。 */
        private const val WALLPAPER_FILE = "wallpaper.jpg"
        private const val REQ_SHIZUKU = 10001
        const val ACTION_STATE_CHANGE = "com.yolotouchhelp.aimbot.STATE_CHANGE"
        const val EXTRA_STATE = "state"
        const val EXTRA_MODEL_NAME = "model_name"
        private const val TELEGRAM_URL = "https://t.me/Xunleiai"
    }

    private val stateListener: (Int, String) -> Unit = { state, modelName ->
        runOnUiThread { setAppState(YoloTouchHelpState.entries[state], modelName) }
    }

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_SHIZUKU && grantResult == PackageManager.PERMISSION_GRANTED) {
            runOnUiThread {
                updatePermissionStates()
                syncPageState()
            }
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data ?: return@registerForActivityResult
        ProjectionHolder.resultCode = result.resultCode
        ProjectionHolder.resultData = data
        ProjectionHolder.modelList = modelList.map { model ->
            ProjectionHolder.ModelEntry(
                model.filename,
                model.displayName,
                model.precision,
                model.inputSize,
                model.outputSize,
                model.description,
                model.classes,
                model.sourcePath
            )
        }
        ProjectionHolder.selectedModelIndex = selectedModelIndex
        startForegroundService(Intent(this, FloatService::class.java))
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri?.let { ConfigManager.exportToUri(this, it) }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { ConfigManager.importFromUri(this, it) }
    }

    private val modelImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { showImportModelDialog(it) }
    }


    private val displayDensity: Float by lazy { resources.displayMetrics.density }

    private var modelList: List<ModelInfo> = emptyList()
    private var selectedModelIndex = 0
    private var appState = YoloTouchHelpState.STANDBY
    private lateinit var webView: WebView
    private var pageReady = false
    private var rootAvailable = false
    private var startupUpdateChecked = false

    /** 冷启动才播启动页；屏幕旋转重建 Activity 时不重复播。 */
    private var coldStart = true

    /** 模型是否就绪：主页据此禁用「启动」并显示进度 */
    @Volatile private var modelReady = false
    @Volatile private var modelStatus = "初始化中…"

    /** 欢迎语音每次启动只播一次 */
    @Volatile private var welcomeVoicePlayed = false

    /** onCreate 时刻，用来判断启动页是否还在播放。 */
    private var createdElapsed = 0L

    private var permissionDialog: HtmlDialogHandle? = null
    private var modelPickerDialog: HtmlDialogHandle? = null
    private var manualDialog: HtmlDialogHandle? = null
    private var changelogDialog: HtmlDialogHandle? = null
    private var acknowledgementsDialog: HtmlDialogHandle? = null
    private var deviceInfoDialog: HtmlDialogHandle? = null
    private var updateDialog: HtmlDialogHandle? = null
    private var noticeDialog: HtmlDialogHandle? = null
    private var currentRemoteUpdate: com.yolotouchhelp.aimbot.net.WeiyanClient.UpdateInfo? = null
    private var pendingUpdateAfterNotice: com.yolotouchhelp.aimbot.net.WeiyanClient.UpdateInfo? = null
    private var remoteChecked = false

    /** The user's DeepSeek key and the last balance it reported; kept between visits to the AI tab. */
    private val aiPrefs by lazy { getSharedPreferences("deepseek", MODE_PRIVATE) }
    private val aiExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val aiHistory = mutableListOf<Pair<String, String>>()
    private var aiBalance: com.yolotouchhelp.aimbot.ai.DeepSeekClient.Balance? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        coldStart = savedInstanceState == null
        createdElapsed = SystemClock.elapsedRealtime()
        // 新的一次启动才重新计时；屏幕旋转导致的重建沿用原来的起点
        if (savedInstanceState == null) sequenceStartAt = createdElapsed
        ConfigManager.init(this)
        loadModelsFromJson()

        val cfgModelIndex = ConfigManager.getConfig().modelIndex
        if (cfgModelIndex !in 0 until modelList.size) {
            ConfigManager.updateConfig { modelIndex = 0 }
        }
        selectedModelIndex = if (cfgModelIndex in 0 until modelList.size) cfgModelIndex else 0
        ProjectionHolder.selectedModelIndex = selectedModelIndex

        setContentView(R.layout.activity_main)
        bindViews()
        setupWebView()

        ProjectionHolder.setStateListener(stateListener)
        ProjectionHolder.setModelIndexListener { idx ->
            runOnUiThread {
                if (idx in modelList.indices) {
                    selectedModelIndex = idx
                    syncPageState()
                }
            }
        }

        // 使用协议弹窗已取消：首次启动直接进入，使用文档改由主页按钮打开。
        initAfterStartup()
    }

    override fun onStart() {
        super.onStart()
        rootAvailable = isRootAvailable()
        if (!rootAvailable) {
            try {
                Shizuku.addRequestPermissionResultListener(shizukuListener)
            } catch (_: Exception) {
            }
            try {
                if (Shizuku.pingBinder() && !isShizukuGranted()) {
                    Shizuku.requestPermission(REQ_SHIZUKU)
                }
            } catch (_: Exception) {
            }
        }
        updatePermissionStates()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStates()
        // 从「主题设置」返回后立刻套用新的壁纸与透明度
        applyTheme()
        if (ProjectionHolder.needsModelReload) {
            ProjectionHolder.needsModelReload = false
            loadDefaultModel()
        }

        val holderIndex = ProjectionHolder.selectedModelIndex
        if (holderIndex in modelList.indices && holderIndex != selectedModelIndex) {
            selectedModelIndex = holderIndex
        }
        syncStateFromHolder()
        refreshPermissionDialog()
        syncModelPickerDialogState()
    }

    override fun onStop() {
        super.onStop()
        if (!rootAvailable) {
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuListener)
            } catch (_: Exception) {
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 横竖屏切换后系统栏高度会变，重新给页面注入留白（不重载页面，避免闪一下）
        applyPageInsets()
        if (::webView.isInitialized) {
            webView.postDelayed({ applyPageInsets() }, 260)
        }
    }

    override fun onDestroy() {
        ProjectionHolder.removeStateListener()
        ProjectionHolder.removeModelIndexListener()
        pageReady = false
        if (isFinishing) stopWelcomeVoice()
        manualDialog?.dialog?.dismiss()
        changelogDialog?.dialog?.dismiss()
        acknowledgementsDialog?.dialog?.dismiss()
        permissionDialog?.dialog?.dismiss()
        modelPickerDialog?.dialog?.dismiss()
        deviceInfoDialog?.dialog?.dismiss()
        updateDialog?.dialog?.dismiss()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("YoloTouchHelpApp")
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun bindViews() {
        webView = findViewById(R.id.mainWebView)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = false
        // 布局宽度按 WebView 自身宽度算（横屏时才会是 800 而不是设备的 363）
        webView.settings.useWideViewPort = false
        webView.settings.loadWithOverviewMode = false
        webView.addJavascriptInterface(WebAppBridge(), "YoloTouchHelpApp")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
                syncPageState()
                // 远程广告方案已停用，这里不再推送
            }
        }
        webView.loadUrl(
            "file:///android_asset/main_ui.html#" + if (coldStart) "cold" else "warm"
        )
    }

    private fun initAfterStartup() {
        android.os.Handler(mainLooper).postDelayed({ loadDefaultModel() }, 500)
        // 远程检查在欢迎语音结束后触发；这里只做一个兜底
        android.os.Handler(mainLooper).postDelayed({ checkForUpdatesOnStartup() }, 15000)
        android.os.Handler(mainLooper).postDelayed({ checkPermissionsOnStart() }, 1500)
    }

    /**
     * 把状态栏 / 导航栏高度交给页面。targetSdk 35 起系统强制边到边布局，WebView 会顶到状态栏下面，
     * 页面靠这两个 CSS 变量给标题和底部导航留出位置。
     */
    private fun applyPageInsets() {
        if (!::webView.isInitialized) return
        val insets = window.decorView.rootWindowInsets
        val topPx = insets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        val bottomPx = insets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
        val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
        val topDp = (topPx / density).toInt()
        val bottomDp = (bottomPx / density).toInt()
        webView.post {
            if (!::webView.isInitialized) return@post
            webView.evaluateJavascript(
                "document.documentElement.style.setProperty('--status-bar-top','${topDp}px');" +
                    "document.documentElement.style.setProperty('--nav-bar-bottom','${bottomDp}px');",
                null
            )
        }
    }

    // -----------------------------------------------------------------------------------------
    // 主题（壁纸 + 遮盖强度）：具体设置在「主题设置」页面里改，这里只负责应用到主页
    // -----------------------------------------------------------------------------------------

    // ---------------------------------------------------------------------------------------
    // 远程公益广告：从 QQ 收藏 / 微云分享页抓取（隐藏 WebView 渲染后取文本与图片）
    // ---------------------------------------------------------------------------------------
    private val remoteAdUrl = "https://sharechain.qq.com/57631cf626f9650dac6359ef77b2faaa?qq_aio_chat_type=2"
    private var adWebView: WebView? = null
    private val remoteAdFetched = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun remoteAdCacheFile(): File = File(filesDir, "remote_ad.json")

    /** 读本地缓存的远程广告，直接推给页面 */
    private fun applyCachedRemoteAd() {
        val f = remoteAdCacheFile()
        if (!f.exists()) return
        try {
            val json = f.readText()
            webView.post {
                webView.evaluateJavascript("window.applyRemoteAd && window.applyRemoteAd($json);", null)
            }
        } catch (_: Exception) {
        }
    }

    /** 启动时抓一次远程广告（失败静默，页面用内置兜底） */
    private fun fetchRemoteAd() {
        val cache = remoteAdCacheFile()
        val fresh = cache.exists() && (System.currentTimeMillis() - cache.lastModified() < 6 * 60 * 60 * 1000L)
        if (fresh) {
            applyCachedRemoteAd()
            return
        }
        try {
            val wv = WebView(this)
            adWebView = wv
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            // 1x1 透明挂到窗口上，否则不会真正渲染
            val root = findViewById<ViewGroup>(android.R.id.content)
            val lp = ViewGroup.LayoutParams(1, 1)
            wv.alpha = 0.01f
            root.addView(wv, lp)

            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 分享页是 SPA，等它渲染完
                    wv.postDelayed({ extractRemoteAd(wv) }, 1500)
                }
            }
            wv.loadUrl(remoteAdUrl)
        } catch (e: Exception) {
            Log.w("YoloTouchHelp_AI", "远程广告抓取失败: ${e.message}")
            webView.post {
                webView.evaluateJavascript("window.adFetchFailed && window.adFetchFailed();", null)
            }
            adWebView?.let { try { (it.parent as? ViewGroup)?.removeView(it); it.destroy() } catch (_: Exception) {} }
            adWebView = null
        }
    }

    /** 从渲染后的页面里取出纯文本与图片地址（图片可能还没加载完，最多重试 3 次） */
    private fun extractRemoteAd(wv: WebView, attempt: Int = 1) {
        val js = """
            (function(){
                var imgs = [];
                var nodes = document.querySelectorAll("img");
                for (var i = 0; i < nodes.length; i++) {
                    var src = nodes[i].currentSrc || nodes[i].src || "";
                    var done = nodes[i].complete && nodes[i].naturalWidth > 0;
                    if (done && src && src.indexOf("data:") !== 0) imgs.push(src);
                }
                return JSON.stringify({ text: (document.body.innerText || ""), images: imgs });
            })();
        """.trimIndent()
        wv.evaluateJavascript(js) { raw ->
            // 解析 + 下载图片都要联网，必须离开主线程
            Thread {
                val payload = try {
                    val unquoted = org.json.JSONTokener(raw).nextValue() as? String ?: raw
                    org.json.JSONObject(unquoted)
                } catch (e: Exception) {
                    null
                }
                val parsed = payload?.let { buildRemoteAdJson(it.optString("text"), it.optJSONArray("images")) }
            if (parsed == null) {
                runOnUiThread {
                    webView.evaluateJavascript("window.adFetchFailed && window.adFetchFailed();", null)
                }
            }
                if (parsed != null) {
                    try { remoteAdCacheFile().writeText(parsed) } catch (_: Exception) {}
                    runOnUiThread {
                        webView.evaluateJavascript("window.applyRemoteAd && window.applyRemoteAd($parsed);", null)
                    }
                    Log.i("YoloTouchHelp_AI", "远程广告已更新")
                }
                wv.post {
                    try { (wv.parent as? ViewGroup)?.removeView(wv); wv.destroy() } catch (_: Exception) {}
                }
                adWebView = null
            }.start()
        }
    }

    /** 下载远程图片并压成 data URL（避免 WebView 明文/防盗链限制，也避免几 MB 的原图） */
    private fun downloadAsDataUrl(url: String, maxWidth: Int): String? {
        if (url.isBlank()) return null
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Chrome/125 Mobile")
            conn.setRequestProperty("Referer", "https://sharechain.qq.com/")
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / sample > maxWidth * 2) sample *= 2
            val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
            val scaled = if (bmp.width > maxWidth) {
                android.graphics.Bitmap.createScaledBitmap(bmp, maxWidth, bmp.height * maxWidth / bmp.width, true)
            } else bmp
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
            val b64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            "data:image/jpeg;base64," + b64
        } catch (e: Exception) {
            Log.w("YoloTouchHelp_AI", "广告图片下载失败: ${e.message}")
            null
        }
    }

    /** 把标记文本解析成广告 JSON */
    private fun buildRemoteAdJson(text: String, images: org.json.JSONArray?): String? {
        if (text.isBlank()) return null
        var title = ""; var subtitle = ""; var link = ""; var button = ""
        val bodyLines = mutableListOf<String>()
        var inBody = false
        val stats = org.json.JSONArray()
        for (line in text.split("\n")) {
            val t = line.trim()
            val isMarker = t.startsWith("【") && t.contains("】")
            when {
                t.startsWith("【标题】") -> { title = t.removePrefix("【标题】").trim(); inBody = false }
                t.startsWith("【副标题】") -> { subtitle = t.removePrefix("【副标题】").trim(); inBody = false }
                t.startsWith("【按钮】") -> { button = t.removePrefix("【按钮】").trim(); inBody = false }
                t.startsWith("【链接】") -> { link = t.removePrefix("【链接】").trim(); inBody = false }
                t.startsWith("【正文】") -> {
                    inBody = true
                    val first = t.removePrefix("【正文】").trim()
                    if (first.isNotEmpty()) bodyLines.add(first)
                }
                t.startsWith("【数据】") -> {
                    inBody = false
                    val parts = t.removePrefix("【数据】").split("|")
                    if (parts.size >= 3) {
                        stats.put(org.json.JSONObject().apply {
                            put("num", parts[0].trim())
                            put("suffix", parts[1].trim())
                            put("label", parts[2].trim())
                        })
                    }
                }
                isMarker -> inBody = false
                inBody && t.isNotEmpty() -> bodyLines.add(t)
            }
        }
        val body = bodyLines.joinToString("<br>")
        if (title.isBlank()) return null
        val portrait = images?.optString(0).orEmpty()
        val landscape = if ((images?.length() ?: 0) > 1) images?.optString(1).orEmpty() else portrait
        return org.json.JSONObject().apply {
            put("id", "remote")
            put("tag", subtitle)
            put("title", title)
            put("body", body.replace("\n", "<br>"))
            put("stats", stats)
            put("foot", subtitle)
            put("linkText", button.ifBlank { "了解更多 · 点击前往 →" })
            put("link", link)
            put("portraitUrl", portrait)
            put("landscapeUrl", landscape)
            put("portraitData", downloadAsDataUrl(portrait, 1080).orEmpty())
            put("landscapeData", downloadAsDataUrl(landscape, 1600).orEmpty())
        }.toString()
    }

    private fun applyTheme() {
        if (!::webView.isInitialized) return
        val wallpaper = ThemePrefs.wallpaper(this)
        val scrim = ThemePrefs.scrim(this)
        val dataUrl = when (wallpaper) {
            ThemePrefs.WALLPAPER_BUILTIN -> assetDataUrl("splash_bg.jpg")
            ThemePrefs.WALLPAPER_CUSTOM -> {
                val file = File(filesDir, WALLPAPER_FILE)
                if (file.exists()) fileDataUrl(file) else null
            }
            else -> null
        }
        val payload = if (dataUrl.isNullOrEmpty()) "''" else "'$dataUrl'"
        val script = "window.YoloTouchHelpUi && window.YoloTouchHelpUi.setTheme($payload, $scrim);"
        webView.post { if (::webView.isInitialized) webView.evaluateJavascript(script, null) }
    }

    private fun assetDataUrl(name: String): String? = runCatching {
        val bytes = assets.open(name).use { it.readBytes() }
        "data:image/jpeg;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }.getOrNull()

    private fun fileDataUrl(file: File): String? = runCatching {
        "data:image/jpeg;base64," + android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
    }.getOrNull()

    /** 打开 QQ 群：优先直接唤起 QQ，失败就把群号复制到剪贴板 */
    private fun openQqGroup() {
        val number = com.yolotouchhelp.aimbot.net.WeiyanConfig.QQ_GROUP
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("mqqapi://card/show_pslcard?src_type=internal&version=1&uin=$number&card_type=group&source=external")
        )
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("QQ群", number))
            Toast.makeText(this, "群号已复制：$number", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openThemeSettings() {
        startActivity(Intent(this, ThemeSettingsActivity::class.java))
    }

    // -----------------------------------------------------------------------------------------
    // 欢迎语音：进入主页时播放一次；设置里可以关掉
    // -----------------------------------------------------------------------------------------
    private var voicePlayer: android.media.MediaPlayer? = null

    private fun playWelcomeVoice(onDone: (() -> Unit)? = null) {
        if (welcomeVoicePlayed) {
            onDone?.invoke()
            return
        }
        welcomeVoicePlayed = true
        if (!ThemePrefs.voiceEnabled(this)) {
            Log.d("YoloTouchHelp_AI", "欢迎语音：开关关闭，跳过")
            onDone?.invoke()
            return
        }
        val current = voicePlayer
        if (current != null && current.isPlaying) {
            // 已经在播了，不要重新来一遍
            onDone?.invoke()
            return
        }
        try {
            voicePlayer?.release()
            voicePlayer = null
            assets.openFd("voice_welcome.mp3").use { afd ->
                val player = android.media.MediaPlayer()
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                player.setOnCompletionListener {
                    Log.d("YoloTouchHelp_AI", "欢迎语音播放完成")
                    it.release()
                    if (voicePlayer === it) voicePlayer = null
                    onDone?.invoke()
                }
                player.setOnErrorListener { _: android.media.MediaPlayer, what: Int, extra: Int ->
                    Log.e("YoloTouchHelp_AI", "欢迎语音播放出错 what=$what extra=$extra")
                    onDone?.invoke()
                    true
                }
                player.prepare()
                player.start()
                voicePlayer = player
                Log.d("YoloTouchHelp_AI", "欢迎语音开始播放，时长 ${player.duration}ms")
            }
        } catch (e: Exception) {
            Log.e("YoloTouchHelp_AI", "欢迎语音播放失败: ${e.message}")
            onDone?.invoke()
        }
    }

    private fun stopWelcomeVoice() {
        try {
            voicePlayer?.release()
        } catch (_: Exception) {
        }
        voicePlayer = null
    }

    /** 悬浮菜单参数的使用文档，从主页左下的「使用文档」按钮打开。 */    private fun showManualDialog() {
        manualDialog?.dialog?.dismiss()
        manualDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_manual.html",
            bridgeName = "ManualHost",
            bridge = SimpleDialogBridge {
                manualDialog?.dialog?.dismiss()
                manualDialog = null
            },
            cancelable = true,
            heightRatio = 0.88f,
            onDismiss = { manualDialog = null }
        )
    }

    private fun dp(value: Int): Int = (value * displayDensity + 0.5f).toInt()

    private fun onFabClick() {
        if (appState != YoloTouchHelpState.STANDBY) {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            ProjectionHolder.clearViews(wm)
            stopService(Intent(this, FloatService::class.java))
            ProjectionHolder.updateState(YoloTouchHelpState.STANDBY.ordinal, ProjectionHolder.currentModelName.ifEmpty { "---" })
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isInjectorAvailable()) {
            showPermissionHelpDialog()
            return
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun checkPermissionsOnStart() {
        if (!Settings.canDrawOverlays(this) || !isInjectorAvailable()) {
            showPermissionHelpDialog()
        }
    }

    private fun updatePermissionStates() {
        rootAvailable = isRootAvailable()
        syncPageState()
    }

    private fun isShizukuGranted(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    private fun isRootAvailable(): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val output = process.inputStream.bufferedReader().use { it.readLine().orEmpty() }
            process.waitFor()
            output.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    private fun isInjectorAvailable(): Boolean {
        return rootAvailable || isShizukuGranted()
    }

    private fun getPrivilegeStatus(): String {
        if (rootAvailable) {
            return "Root"
        }
        return try {
            when {
                !Shizuku.pingBinder() -> "Shizuku 连接中"
                isShizukuGranted() -> "Shizuku 已授权"
                else -> "Shizuku 未授权"
            }
        } catch (_: Exception) {
            "Shizuku 不可用"
        }
    }

    private fun getOverlayStatus(): String {
        return if (Settings.canDrawOverlays(this)) "已开启" else "未开启"
    }

    private fun getTouchStatus(): String {
        return when {
            appState == YoloTouchHelpState.STANDBY -> "等待触摸服务"
            rootAvailable -> "Root 触摸注入"
            isShizukuGranted() -> "Shizuku 触摸注入"
            else -> "等待权限"
        }
    }

    private fun showPermissionHelpDialog() {
        permissionDialog?.dialog?.dismiss()
        permissionDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_permission.html",
            bridgeName = "PermissionHost",
            bridge = PermissionDialogBridge(),
            cancelable = true,
            heightRatio = 0.62f,
            onDismiss = { permissionDialog = null }
        )
    }

    private fun refreshPermissionDialog() {
        val handle = permissionDialog ?: return
        val privilegeStatus = getPrivilegeStatus()
        val payload = JSONObject().apply {
            put("privilegeValue", privilegeStatus)
            put("overlayValue", getOverlayStatus())
            put("canGrantPrivilege", !rootAvailable && !privilegeStatus.contains("已授权") && !privilegeStatus.contains("连接中"))
            put("canGrantOverlay", !Settings.canDrawOverlays(this@MainActivity))
        }
        handle.webView.post {
            val script = "window.PermissionDialog && window.PermissionDialog.render(${JSONObject.quote(payload.toString())});"
            handle.webView.evaluateJavascript(script, null)
        }
    }

    private fun showMainMenuDialog() {
        val labels = arrayOf("导出配置", "导入配置", "导入模型", "更新日志", "高级设置")
        MaterialAlertDialogBuilder(this)
            .setTitle("更多操作")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> exportLauncher.launch("aimbot_config.json")
                    1 -> importLauncher.launch(arrayOf("application/json"))
                    2 -> modelImportLauncher.launch(arrayOf("application/octet-stream", "application/x-tflite", "*/*"))
                    3 -> showChangelogDialog()
                    4 -> openSettings()
                }
            }
            .show()
    }

    private fun showModelPickerDialog() {
        if (modelList.isEmpty()) {
            Toast.makeText(this, "当前没有可用模型", Toast.LENGTH_SHORT).show()
            return
        }
        modelPickerDialog?.dialog?.dismiss()
        modelPickerDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_model_picker.html",
            bridgeName = "ModelPickerHost",
            bridge = ModelPickerDialogBridge(),
            cancelable = true,
            heightRatio = 0.72f,
            onDismiss = { modelPickerDialog = null }
        )
    }

    private fun openTelegram() {
        openExternalUrl(
            url = TELEGRAM_URL,
            chooserTitle = "选择应用打开 Telegram",
            notFoundMessage = "未找到可打开 Telegram 的应用",
            failureMessage = "打开 Telegram 失败"
        )
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private var remoteCheckPending = false

    /** 语音播完再查远程，避免公告弹窗和欢迎语音同时出现 */
    private fun scheduleRemoteCheck(delayMs: Long) {
        if (remoteChecked) return
        if (remoteCheckPending) return
        remoteCheckPending = true
        android.os.Handler(mainLooper).postDelayed({
            remoteCheckPending = false
            checkForUpdatesOnStartup()
        }, delayMs)
    }

    private fun checkForUpdatesOnStartup() {
        if (startupUpdateChecked) return
        startupUpdateChecked = true
        checkForUpdates(showNoUpdateToast = false)
    }

    /** 微验后台：公告 + 强制更新。网络请求放子线程。 */
    private fun checkForUpdates(showNoUpdateToast: Boolean) {
        if (showNoUpdateToast) Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        Thread {
            val notice = com.yolotouchhelp.aimbot.net.WeiyanClient.fetchNotice()
            val remoteUpdate = com.yolotouchhelp.aimbot.net.WeiyanClient.fetchUpdateV2()
                ?: com.yolotouchhelp.aimbot.net.WeiyanClient.fetchUpdate(versionCodeLong())
                ?: notice?.update
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val text = notice?.text.orEmpty()
                // 按需求：每次进入主页都弹公告（主题设置里的开关可以关掉）
                val noticeUnread = text.isNotBlank() && ThemePrefs.noticeAuto(this)
                val hasUpdate = remoteUpdate != null && isNewerVersion(remoteUpdate!!.version)

                if (hasUpdate && noticeUnread) {
                    // 有新版本时先弹公告，关掉公告再弹强制更新
                    pendingUpdateAfterNotice = remoteUpdate
                    showNoticeDialog(text)
                    return@runOnUiThread
                }
                if (hasUpdate) {
                    showRemoteUpdateDialog(remoteUpdate!!)
                    return@runOnUiThread
                }
                if (noticeUnread) {
                    showNoticeDialog(text)
                } else if (showNoUpdateToast) {
                    Toast.makeText(this, "当前已是最新版本", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun versionCodeLong(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    /**
     * 判断远端版本是否更新：按段位逐段比较（1.02.93 > 1.1，1.02.94 > 1.02.93）。
     * 远端只给纯数字且 >= 100 时，按内部版本号 versionCode 比较。
     */
    private fun isNewerVersion(remote: String): Boolean {
        val digits = remote.split(Regex("[^0-9]+")).filter { it.isNotBlank() }
        if (digits.isEmpty()) return false
        if (digits.size == 1) {
            val code = digits[0].toLongOrNull() ?: 0L
            if (code >= 100) return code > versionCodeLong()
        }
        val remoteParts = digits.map { it.toLongOrNull() ?: 0L }
        val currentParts = getAppVersionName()
            .split(Regex("[^0-9]+")).filter { it.isNotBlank() }.map { it.toLongOrNull() ?: 0L }
        val size = maxOf(remoteParts.size, currentParts.size)
        for (index in 0 until size) {
            val remoteValue = remoteParts.getOrElse(index) { 0L }
            val currentValue = currentParts.getOrElse(index) { 0L }
            if (remoteValue != currentValue) return remoteValue > currentValue
        }
        return false
    }

    /** 设置页手动查看公告（不受「只弹一次」限制） */
    private fun fetchNoticeManually() {
        Toast.makeText(this, "正在获取公告…", Toast.LENGTH_SHORT).show()
        Thread {
            val notice = com.yolotouchhelp.aimbot.net.WeiyanClient.fetchNotice()
            runOnUiThread {
                val text = notice?.text.orEmpty()
                if (text.isBlank()) {
                    Toast.makeText(this, "暂时没有公告", Toast.LENGTH_SHORT).show()
                } else {
                    showNoticeDialog(text)
                }
            }
        }.start()
    }

    private fun showNoticeDialog(text: String) {
        // 记住这条公告，内容不变就不再打扰
        getSharedPreferences("weiyan", MODE_PRIVATE)
            .edit()
            .putString("notice_seen", text.hashCode().toString())
            .putLong("notice_shown_at", System.currentTimeMillis())
            .apply()
        noticeDialog?.dialog?.dismiss()
        noticeDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_notice.html",
            bridgeName = "NoticeHost",
            bridge = NoticeDialogBridge(text),
            // 只能点「我知道了」关闭：关掉后如果还有待更新版本，要接着弹更新
            cancelable = false,
            heightRatio = 0.62f,
            onDismiss = { noticeDialog = null }
        )
    }

    private fun showRemoteUpdateDialog(info: com.yolotouchhelp.aimbot.net.WeiyanClient.UpdateInfo) {
        currentRemoteUpdate = info
        updateDialog?.dialog?.dismiss()
        updateDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_update.html",
            bridgeName = "UpdateHost",
            bridge = UpdateDialogBridge(),
            cancelable = false,
            heightRatio = 0.66f,
            onDismiss = { updateDialog = null }
        )
    }

    private fun showChangelogDialog() {
        changelogDialog?.dialog?.dismiss()
        changelogDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_changelog.html",
            bridgeName = "DialogHost",
            bridge = SimpleDialogBridge { changelogDialog?.dialog?.dismiss() },
            cancelable = true,
            heightRatio = 0.84f,
            onDismiss = { changelogDialog = null }
        )
    }

    private fun showAcknowledgementsDialog() {
        acknowledgementsDialog?.dialog?.dismiss()
        acknowledgementsDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_acknowledgements.html",
            bridgeName = "AcknowledgementsHost",
            bridge = AcknowledgementsDialogBridge(),
            cancelable = true,
            heightRatio = 0.84f,
            onDismiss = { acknowledgementsDialog = null }
        )
    }

    private fun showDeviceInfoDialog() {
        deviceInfoDialog?.dialog?.dismiss()
        deviceInfoDialog = showHtmlDialog(
            assetPath = "file:///android_asset/dialog_device_info.html",
            bridgeName = "DeviceInfoHost",
            bridge = DeviceInfoDialogBridge(),
            cancelable = true,
            heightRatio = 0.58f,
            onDismiss = { deviceInfoDialog = null }
        )
    }

    private fun exitApplication() {
        if (appState != YoloTouchHelpState.STANDBY) {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            ProjectionHolder.clearViews(wm)
            stopService(Intent(this, FloatService::class.java))
            ProjectionHolder.updateState(YoloTouchHelpState.STANDBY.ordinal, ProjectionHolder.currentModelName.ifEmpty { "---" })
        }
        finishAffinity()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask()
        }
    }

    private fun openExternalUrl(
        url: String,
        chooserTitle: String = "选择浏览器打开链接",
        notFoundMessage: String = "未找到可打开链接的应用",
        failureMessage: String = "打开链接失败"
    ) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            startActivity(Intent.createChooser(intent, chooserTitle))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, notFoundMessage, Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, failureMessage, Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showHtmlDialog(
        assetPath: String,
        bridgeName: String,
        bridge: Any,
        cancelable: Boolean,
        heightRatio: Float = 0.72f,
        onDismiss: (() -> Unit)? = null
    ): HtmlDialogHandle {
        val dialogHeight = (resources.displayMetrics.heightPixels * heightRatio).toInt()
        val dialogWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            addJavascriptInterface(bridge, bridgeName)
            webViewClient = object : WebViewClient() {}
            loadUrl(assetPath)
        }

        val container = FrameLayout(this).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(
                dialogWebView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dialogHeight
                )
            )
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(container)
            .setCancelable(cancelable)
            .create()

        dialog.setOnDismissListener {
            dialogWebView.removeJavascriptInterface(bridgeName)
            dialogWebView.destroy()
            onDismiss?.invoke()
        }

        dialog.show()
        dialogWebView.requestFocus()
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.96f).toInt(),
            dialogHeight + dp(16)
        )
        return HtmlDialogHandle(dialog, dialogWebView)
    }

    fun setAppState(state: YoloTouchHelpState, modelName: String = ProjectionHolder.currentModelName.ifEmpty { "---" }) {
        appState = state
        ProjectionHolder.currentModelName = modelName
        syncPageState()
    }

    private fun syncStateFromHolder() {
        val stateOrdinal = ProjectionHolder.currentState.coerceIn(0, YoloTouchHelpState.entries.lastIndex)
        appState = YoloTouchHelpState.entries[stateOrdinal]
        syncPageState()
    }

    private fun syncPageState() {
        if (!pageReady || !::webView.isInitialized) return
        val payload = buildPagePayload()
        webView.post {
            if (!pageReady) return@post
            val script = "window.YoloTouchHelpUi && window.YoloTouchHelpUi.render(${JSONObject.quote(payload.toString())});"
            webView.evaluateJavascript(script, null)
        }
    }

    private fun buildPagePayload(): JSONObject {
        val model = modelList.getOrNull(selectedModelIndex)
        return JSONObject().apply {
            put("statusText", statusLabel(appState))
            put("running", appState != YoloTouchHelpState.STANDBY)
            put("modelReady", modelReady)
            put("modelStatus", modelStatus)
            put("versionName", getAppVersionName())
            put("backend", ProjectionHolder.currentModelName.ifEmpty { "---" })
            put("privilegeValue", getPrivilegeStatus())
            put("overlayValue", getOverlayStatus())
            put("touchValue", getTouchStatus())
            put("androidVersion", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("deviceName", buildDeviceName())
            put("projectIntro", "本项目是个公益开源项目 会持续长久更新")
            put("splashEnabled", ThemePrefs.splashEnabled(this@MainActivity))
            put("adEnabled", ThemePrefs.adEnabled(this@MainActivity))
            put("voiceEnabled", ThemePrefs.voiceEnabled(this@MainActivity))
            put(
                "startupElapsedMs",
                if (sequenceStartAt > 0) {
                    (SystemClock.elapsedRealtime() - sequenceStartAt).coerceAtLeast(0L)
                } else {
                    0L // 没有起点（进程被回收后恢复）就当刚启动，从头播
                }
            )
            put("model", buildModelJson(model))
            put("models", JSONArray().apply { modelList.forEach { put(it.displayName) } })
        }
    }

    private fun syncModelPickerDialogState() {
        val handle = modelPickerDialog ?: return
        val payload = JSONObject().apply {
            put("selectedIndex", selectedModelIndex)
            put(
                "models",
                JSONArray().apply {
                    modelList.forEachIndexed { index, model ->
                        put(
                            JSONObject().apply {
                                put("index", index)
                                put("displayName", model.displayName)
                                put("precision", model.precision)
                                put("inputSize", model.inputSize)
                                put("description", model.description)
                                put("imported", model.sourcePath != null)
                            }
                        )
                    }
                }
            )
        }
        handle.webView.post {
            val script = "window.ModelPickerDialog && window.ModelPickerDialog.render(${JSONObject.quote(payload.toString())});"
            handle.webView.evaluateJavascript(script, null)
        }
    }

    private fun syncDeviceInfoDialogState() {
        val handle = deviceInfoDialog ?: return
        val payload = JSONObject().apply {
            put("androidVersion", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            put("deviceName", buildDeviceName())
            put("deviceExtra", "${Build.MANUFACTURER.orEmpty()} / ${Build.DEVICE.orEmpty()} / ${Build.PRODUCT.orEmpty()}")
            put("appVersion", getAppVersionName())
        }
        handle.webView.post {
            val script = "window.DeviceInfoDialog && window.DeviceInfoDialog.render(${JSONObject.quote(payload.toString())});"
            handle.webView.evaluateJavascript(script, null)
        }
    }

    private fun buildModelJson(model: ModelInfo?): JSONObject {
        return JSONObject().apply {
            put("displayName", model?.displayName ?: "暂无模型")
            put("precision", model?.precision ?: "-")
            put("inputSize", model?.inputSize ?: JSONObject.NULL)
            put("outputSize", model?.outputSize ?: JSONObject.NULL)
            put("description", model?.description ?: "-")
            put(
                "classesSummary",
                if (model == null || model.classes.isEmpty()) {
                    "-"
                } else {
                    model.classes.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}:${it.value}" }
                }
            )
        }
    }

    private fun statusLabel(state: YoloTouchHelpState): String {
        return when (state) {
            YoloTouchHelpState.STANDBY -> "待机中"
            YoloTouchHelpState.RUNNING -> "运行中"
            YoloTouchHelpState.INFERENCING -> "推理中"
        }
    }

    private fun getAppVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    private fun buildDeviceName(): String {
        val brand = Build.BRAND.orEmpty().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val model = Build.MODEL.orEmpty()
        return listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Unknown Device" }
    }

    private fun loadModelsFromJson() {
        val builtInModels = try {
            val jsonString = assets.open("models.json").bufferedReader().use { it.readText() }
            parseModelArray(JSONObject(jsonString).getJSONArray("models"))
        } catch (e: Exception) {
            Log.e("YoloTouchHelp_AI", "Failed to load models from JSON: ${e.message}", e)
            emptyList()
        }
        modelList = builtInModels + loadUserModels()
        ProjectionHolder.modelList = modelList.map { it.toProjectionEntry() }
        Log.d("YoloTouchHelp_AI", "Loaded ${modelList.size} models")
    }

    private fun parseModelArray(modelsArray: JSONArray): List<ModelInfo> {
        return (0 until modelsArray.length()).mapNotNull { index ->
            try {
                parseModelInfo(modelsArray.getJSONObject(index))
            } catch (e: Exception) {
                Log.e("YoloTouchHelp_AI", "模型配置解析失败: ${e.message}", e)
                null
            }
        }
    }

    private fun parseModelInfo(model: JSONObject): ModelInfo {
        val classesMap = mutableMapOf<Int, String>()
        if (model.has("classes")) {
            val classesObj = model.getJSONObject("classes")
            classesObj.keys().forEach { key -> classesMap[key.toInt()] = classesObj.getString(key) }
        }
        return ModelInfo(
            filename = model.getString("filename"),
            displayName = model.getString("displayName"),
            precision = model.optString("precision", "CUSTOM"),
            inputSize = model.optInt("inputSize", 0),
            outputSize = model.optInt("outputSize", 0),
            description = model.optString("description", "用户导入模型"),
            classes = classesMap,
            sourcePath = model.optString("sourcePath").ifBlank { null }
        )
    }

    private fun loadUserModels(): List<ModelInfo> {
        val file = File(filesDir, USER_MODELS_FILE)
        if (!file.exists()) return emptyList()
        return try {
            parseModelArray(JSONObject(file.readText()).getJSONArray("models"))
                .filter { it.sourcePath?.let { path -> File(path).exists() } == true }
        } catch (e: Exception) {
            Log.e("YoloTouchHelp_AI", "用户模型读取失败: ${e.message}", e)
            emptyList()
        }
    }

    private fun saveUserModels() {
        val userModels = modelList.filter { it.sourcePath != null }
        val root = JSONObject().apply {
            put("models", JSONArray().apply { userModels.forEach { put(it.toJson()) } })
        }
        File(filesDir, USER_MODELS_FILE).writeText(root.toString())
    }

    private fun ModelInfo.toJson(): JSONObject {
        return JSONObject().apply {
            put("filename", filename)
            put("displayName", displayName)
            put("precision", precision)
            put("inputSize", inputSize)
            put("outputSize", outputSize)
            put("description", description)
            put("sourcePath", sourcePath)
            put("classes", JSONObject().apply {
                classes.entries.sortedBy { it.key }.forEach { put(it.key.toString(), it.value) }
            })
        }
    }

    private fun ModelInfo.toProjectionEntry(): ProjectionHolder.ModelEntry {
        return ProjectionHolder.ModelEntry(
            filename,
            displayName,
            precision,
            inputSize,
            outputSize,
            description,
            classes,
            sourcePath
        )
    }

    private fun loadModel(filename: String) {
        val model = modelList.find { it.filename == filename }
        val modelFile = resolveModelFile(model ?: ModelInfo(filename, filename, "CUSTOM", 0, 0, filename))
        // 模型初始化（清缓存 + 拷贝 + QNN 编译）很慢，必须离开主线程，
        // 否则启动页在 WebView 里根本画不出来，用户只会看到系统白屏。
        Thread({
            // 悬浮窗服务在跑的时候由它自己加载模型；这里再 init 会和服务里的推理抢同一个解释器，
            // 表现为"启动后不识别 / 突然很卡"。
            if (ProjectionHolder.currentState != 0) {
                Log.i("YoloTouchHelp_AI", "服务运行中，跳过主页面重复初始化模型")
                modelReady = true
                modelStatus = "就绪"
                runOnUiThread { syncPageState() }
                return@Thread
            }
            modelReady = false
            modelStatus = "加载模型中…"
            runOnUiThread { syncPageState() }
            try {
                val qnnCache = File(cacheDir, "qnn")
                // 只有换了模型才清缓存：每次启动都清会强制重新编译，白白拖慢启动
                val cachePrefs = getSharedPreferences("model_cache", MODE_PRIVATE)
                val lastModel = cachePrefs.getString("last_model", null)
                if (lastModel != filename && qnnCache.exists()) {
                    qnnCache.deleteRecursively()
                }
                qnnCache.mkdirs()
                prepareModelFile(model ?: ModelInfo(filename, filename, "CUSTOM", 0, 0, filename), modelFile)

                val config = ConfigManager.getConfig()
                JniCallBack.setForceCpu(config.useCpuInference)
                JniCallBack.setCpuThreads(config.cpuThreadCount)
                val success = synchronized(JniCallBack.initLock) {
                    JniCallBack.init(modelFile.absolutePath)
                }
                modelReady = true
                modelStatus = if (success) "就绪" else "模型加载失败"
                runOnUiThread { syncPageState() }
                if (success) {
                    cachePrefs.edit().putString("last_model", filename).apply()
                    ProjectionHolder.currentModelName = JniCallBack.getBackend()
                    runOnUiThread { syncPageState() }
                    // 启动序列（启动页 + 广告）还在播时，先别弹 toast 盖在上面
                    val sequenceElapsed = if (sequenceStartAt > 0) SystemClock.elapsedRealtime() - sequenceStartAt else 0L
                    if (sequenceElapsed > 8500 && !isFinishing) {
                        runOnUiThread {
                            Toast.makeText(this, "模型加载成功", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("YoloTouchHelp_AI", "模型加载异常: ${e.message}", e)
            }
        }, "model-init").start()
    }

    private fun resolveModelFile(model: ModelInfo): File {
        return model.sourcePath?.let { File(it) } ?: File(filesDir, model.filename)
    }

    private fun prepareModelFile(model: ModelInfo, modelFile: File) {
        if (model.sourcePath != null) return
        if (!modelFile.exists()) {
            modelFile.parentFile?.mkdirs()
            assets.open(model.filename).use { input ->
                FileOutputStream(modelFile).use { output -> input.copyTo(output) }
            }
        }
        if (model.filename.endsWith(".param")) {
            val binFilename = model.filename.replace(".param", ".bin")
            val binFile = File(filesDir, binFilename)
            if (!binFile.exists()) {
                assets.open(binFilename).use { input ->
                    FileOutputStream(binFile).use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun syncModelToFloatService() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val running = am.getRunningServices(100).any {
            it.service.className == FloatService::class.java.name
        }
        if (running) {
            startForegroundService(Intent(this, FloatService::class.java).apply {
                action = "SYNC_MODEL"
            })
        }
    }

    private fun loadDefaultModel() {
        if (modelList.isEmpty()) return
        loadModel(modelList[selectedModelIndex.coerceIn(0, modelList.lastIndex)].filename)
    }

    private fun showImportModelDialog(uri: Uri) {
        val modelNameInput = createImportInput("模型名称", queryFileName(uri).substringBeforeLast('.'))
        val inputSizeInput = createImportInput("输入尺寸，例如 256", "256").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val classesInput = createImportInput("0:head,1:body", "0:head")
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(18))
            addView(createImportLabel("模型名称"))
            addView(modelNameInput)
            addView(createImportLabel("输入尺寸"))
            addView(inputSizeInput)
            addView(createImportLabel("类别"))
            addView(classesInput)
            addView(TextView(this@MainActivity).apply {
                text = "格式：类别ID:名称，多个用英文逗号分隔，例如 0:body,1:head"
                setTextColor(Color.parseColor("#6b7280"))
                textSize = 12f
                setPadding(0, dp(6), 0, 0)
            })
        }
        val scrollView = ScrollView(this).apply {
            isFillViewport = false
            addView(container)
        }
        classesInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) scrollView.postDelayed({ scrollView.smoothScrollTo(0, classesInput.bottom) }, 180)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("导入模型")
            .setView(scrollView)
            .setNegativeButton("取消", null)
            .setPositiveButton("导入") { _, _ ->
                importModelFromUri(uri, modelNameInput.text.toString(), inputSizeInput.text.toString(), classesInput.text.toString())
            }
            .create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            modelNameInput.requestFocus()
        }
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT
        )
    }

    private fun createImportLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#6b7280"))
            textSize = 12f
            setPadding(0, dp(12), 0, dp(6))
        }
    }

    private fun createImportInput(hintText: String, value: String): EditText {
        return EditText(this).apply {
            hint = hintText
            setText(value)
            setSingleLine(true)
            textSize = 16f
            setTextColor(Color.parseColor("#1f2937"))
            setHintTextColor(Color.parseColor("#9ca3af"))
            background = null
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
    }

    private fun importModelFromUri(uri: Uri, displayName: String, inputSizeText: String, classesText: String) {
        val originalName = queryFileName(uri)
        if (!originalName.endsWith(".tflite", ignoreCase = true)) {
            Toast.makeText(this, "目前仅支持导入 .tflite 模型", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val importDir = File(filesDir, IMPORTED_MODELS_DIR).apply { mkdirs() }
            val safeName = buildImportedModelFilename(originalName)
            val targetFile = File(importDir, safeName)
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("无法读取模型文件")

            val model = ModelInfo(
                filename = safeName,
                displayName = displayName.ifBlank { originalName.substringBeforeLast('.') },
                precision = "CUSTOM",
                inputSize = inputSizeText.toIntOrNull()?.takeIf { it > 0 } ?: 0,
                outputSize = 0,
                description = "用户导入模型",
                classes = parseClassesText(classesText),
                sourcePath = targetFile.absolutePath
            )
            modelList = modelList + model
            selectedModelIndex = modelList.lastIndex
            ProjectionHolder.modelList = modelList.map { it.toProjectionEntry() }
            ProjectionHolder.selectedModelIndex = selectedModelIndex
            ConfigManager.updateConfig { modelIndex = selectedModelIndex }
            saveUserModels()
            loadModel(model.filename)
            syncModelToFloatService()
            syncPageState()
            syncModelPickerDialogState()
            Toast.makeText(this, "模型导入成功", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e("YoloTouchHelp_AI", "模型导入失败: ${e.message}", e)
            Toast.makeText(this, "模型导入失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteImportedModel(index: Int) {
        val model = modelList.getOrNull(index) ?: return
        val sourcePath = model.sourcePath ?: return
        val wasSelected = index == selectedModelIndex
        val file = File(sourcePath)
        if (file.exists()) file.delete()
        modelList = modelList.filterIndexed { itemIndex, _ -> itemIndex != index }
        selectedModelIndex = when {
            modelList.isEmpty() -> 0
            index < selectedModelIndex -> selectedModelIndex - 1
            wasSelected -> selectedModelIndex.coerceAtMost(modelList.lastIndex)
            else -> selectedModelIndex
        }
        ProjectionHolder.modelList = modelList.map { it.toProjectionEntry() }
        ProjectionHolder.selectedModelIndex = selectedModelIndex
        ConfigManager.updateConfig { modelIndex = selectedModelIndex }
        saveUserModels()
        if (modelList.isNotEmpty() && wasSelected) {
            loadModel(modelList[selectedModelIndex].filename)
            syncModelToFloatService()
        }
        syncPageState()
        syncModelPickerDialogState()
        Toast.makeText(this, "模型已删除", Toast.LENGTH_SHORT).show()
    }

    private fun queryFileName(uri: Uri): String {
        return contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: "custom_model.tflite"
    }

    private fun buildImportedModelFilename(originalName: String): String {
        val base = originalName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "custom_model" }
        return "${base}_${System.currentTimeMillis()}.tflite"
    }

    private fun parseClassesText(text: String): Map<Int, String> {
        return text.split(',', '\n')
            .mapNotNull { item ->
                val parts = item.trim().split(':', limit = 2)
                val id = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: return@mapNotNull null
                val name = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "class$id" }
                id to name
            }
            .toMap()
            .ifEmpty { mapOf(0 to "head") }
    }

    // -------------------------------------------------------------------------------------------
    // DeepSeek: state pushed to the AI tab, balance and chat fetched off the UI thread.
    // -------------------------------------------------------------------------------------------
    private fun aiKey(): String = aiPrefs.getString("api_key", "").orEmpty()

    private fun pushAiState() {
        if (!::webView.isInitialized) return
        val key = aiKey()
        val payload = JSONObject().apply {
            put("hasKey", key.isNotEmpty())
            put("keyMasked", if (key.length <= 8) "****" else "${key.take(6)}…${key.takeLast(4)}")
            put("balance", aiBalance?.let { balance ->
                JSONObject().apply {
                    put("available", balance.available)
                    put("currency", balance.currency)
                    put("total", balance.total)
                    put("granted", balance.granted)
                    put("toppedUp", balance.toppedUp)
                }
            } ?: JSONObject.NULL)
        }
        pushAiScript("window.YoloTouchHelpAi && window.YoloTouchHelpAi.onState(${JSONObject.quote(payload.toString())});")
    }

    private fun pushAiChat(role: String, text: String) {
        pushAiScript(
            "window.YoloTouchHelpAi && window.YoloTouchHelpAi.onChat(" +
                "${JSONObject.quote(role)}, ${JSONObject.quote(text)});",
        )
    }

    private fun pushAiChatCleared() {
        pushAiScript("window.YoloTouchHelpAi && window.YoloTouchHelpAi.onChatCleared();")
    }

    private fun pushAiBusy(busy: Boolean) {
        pushAiScript("window.YoloTouchHelpAi && window.YoloTouchHelpAi.onBusy($busy);")
    }

    private fun pushAiError(message: String) {
        pushAiScript("window.YoloTouchHelpAi && window.YoloTouchHelpAi.onError(${JSONObject.quote(message)});")
    }

    private fun pushAiScript(script: String) {
        if (!::webView.isInitialized) return
        webView.post {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun aiSaveKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            pushAiError("API Key 不能为空")
            return
        }
        aiPrefs.edit().putString("api_key", trimmed).apply()
        aiHistory.clear()
        aiBalance = null
        pushAiState()
        aiRefreshBalance()
    }

    private fun aiClearKey() {
        aiPrefs.edit().remove("api_key").apply()
        aiHistory.clear()
        aiBalance = null
        pushAiState()
    }

    private fun aiRefreshBalance() {
        val key = aiKey()
        if (key.isEmpty()) {
            pushAiError("请先填写 API Key")
            return
        }
        pushAiBusy(true)
        aiExecutor.execute {
            val result = runCatching { com.yolotouchhelp.aimbot.ai.DeepSeekClient.balance(key) }
            runOnUiThread {
                pushAiBusy(false)
                result.onSuccess { balance ->
                    aiBalance = balance
                    pushAiState()
                }.onFailure { error -> pushAiError(error.message ?: "查询余额失败") }
            }
        }
    }

    private fun aiSend(text: String) {
        val key = aiKey()
        if (key.isEmpty()) {
            pushAiError("请先填写 API Key")
            return
        }
        val message = text.trim()
        if (message.isEmpty()) return
        aiHistory.add("user" to message)
        pushAiChat("user", message)
        pushAiBusy(true)
        val history = aiHistory.toList()
        aiExecutor.execute {
            val result = runCatching { com.yolotouchhelp.aimbot.ai.DeepSeekClient.chat(key, history) }
            runOnUiThread {
                pushAiBusy(false)
                result.onSuccess { answer ->
                    aiHistory.add("assistant" to answer)
                    pushAiChat("assistant", answer)
                }.onFailure { error -> pushAiError(error.message ?: "请求失败") }
            }
        }
    }

    inner class WebAppBridge {
        // -----------------------------------------------------------------------------------
        // DeepSeek: the key stays in this app's preferences, the calls run off the UI thread, and
        // every result comes back to the page through window.YoloTouchHelpAi.
        // -----------------------------------------------------------------------------------
        @JavascriptInterface
        fun deepseekState() {
            runOnUiThread { pushAiState() }
        }

        @JavascriptInterface
        fun deepseekSaveKey(key: String) {
            runOnUiThread { aiSaveKey(key) }
        }

        @JavascriptInterface
        fun deepseekClearKey() {
            runOnUiThread { aiClearKey() }
        }

        @JavascriptInterface
        fun deepseekRefreshBalance() {
            aiRefreshBalance()
        }

        @JavascriptInterface
        fun deepseekSend(text: String) {
            aiSend(text)
        }

        @JavascriptInterface
        fun deepseekClearChat() {
            runOnUiThread {
                aiHistory.clear()
                pushAiChatCleared()
            }
        }

        @JavascriptInterface
        fun onPageReady() {
            runOnUiThread {
                pageReady = true
                applyPageInsets()
                applyTheme()
                syncPageState()
            }
        }

        @JavascriptInterface
        fun toggleAimbot() {
            if (!modelReady && appState == YoloTouchHelpState.STANDBY) {
                runOnUiThread { Toast.makeText(this@MainActivity, "正在初始化模型，请稍候", Toast.LENGTH_SHORT).show() }
                return
            }
            runOnUiThread { onFabClick() }
        }

        @JavascriptInterface
        fun showModelPicker() {
            runOnUiThread { showModelPickerDialog() }
        }

        @JavascriptInterface
        fun openPermissionHelp() {
            runOnUiThread { showPermissionHelpDialog() }
        }

        @JavascriptInterface
        fun exportConfig() {
            runOnUiThread { exportLauncher.launch("aimbot_config.json") }
        }

        @JavascriptInterface
        fun importConfig() {
            runOnUiThread { importLauncher.launch(arrayOf("application/json")) }
        }

        @JavascriptInterface
        fun importModel() {
            runOnUiThread { modelImportLauncher.launch(arrayOf("application/octet-stream", "application/x-tflite", "*/*")) }
        }

        @JavascriptInterface
        fun openSettings() {
            runOnUiThread { this@MainActivity.openSettings() }
        }

        @JavascriptInterface
        fun checkUpdate() {
            runOnUiThread { checkForUpdates(showNoUpdateToast = true) }
        }

        @JavascriptInterface
        fun openTelegram() {
            runOnUiThread { this@MainActivity.openTelegram() }
        }

        @JavascriptInterface
        fun openChangelog() {
            runOnUiThread { showChangelogDialog() }
        }

        @JavascriptInterface
        fun openManual() {
            runOnUiThread { showManualDialog() }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                openExternalUrl(
                    url = url,
                    chooserTitle = "选择浏览器打开链接",
                    notFoundMessage = "未找到可打开链接的应用",
                    failureMessage = "打开链接失败"
                )
            }
        }

        @JavascriptInterface
        fun openNotice() {
            runOnUiThread { fetchNoticeManually() }
        }

        @JavascriptInterface
        fun openThemeSettings() {
            runOnUiThread { this@MainActivity.openThemeSettings() }
        }

        /** 主页真正显示出来时调用一次：按设置播放欢迎语音 */
        @JavascriptInterface
        fun onHomeShown() {
            runOnUiThread {
                // 语音和远程检查（弹窗）同时进行，不再等语音播完
                playWelcomeVoice()
                scheduleRemoteCheck(300)
            }
        }

        @JavascriptInterface
        fun openAcknowledgements() {
            runOnUiThread { showAcknowledgementsDialog() }
        }

        @JavascriptInterface
        fun openDeviceInfo() {
            runOnUiThread { showDeviceInfoDialog() }
        }

        @JavascriptInterface
        fun exitApp() {
            runOnUiThread { exitApplication() }
        }
    }


    inner class SimpleDialogBridge(
        private val onClose: () -> Unit
    ) {
        @JavascriptInterface
        fun close() {
            runOnUiThread { onClose() }
        }
    }

    inner class PermissionDialogBridge {
        @JavascriptInterface
        fun onPageReady() {
            runOnUiThread { refreshPermissionDialog() }
        }

        @JavascriptInterface
        fun grantPrivilege() {
            runOnUiThread {
                try {
                    if (!rootAvailable) {
                        Shizuku.requestPermission(REQ_SHIZUKU)
                    }
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Shizuku 不可用", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun grantOverlay() {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { permissionDialog?.dialog?.dismiss() }
        }
    }

    inner class ModelPickerDialogBridge {
        @JavascriptInterface
        fun onPageReady() {
            runOnUiThread { syncModelPickerDialogState() }
        }

        @JavascriptInterface
        fun selectModel(index: Int) {
            runOnUiThread {
                if (index !in modelList.indices) return@runOnUiThread
                selectedModelIndex = index
                ProjectionHolder.selectedModelIndex = index
                ConfigManager.updateConfig { modelIndex = index }
                loadModel(modelList[index].filename)
                syncModelToFloatService()
                syncPageState()
                modelPickerDialog?.dialog?.dismiss()
            }
        }

        @JavascriptInterface
        fun importModel() {
            runOnUiThread { modelImportLauncher.launch(arrayOf("application/octet-stream", "application/x-tflite", "*/*")) }
        }

        @JavascriptInterface
        fun deleteModel(index: Int) {
            runOnUiThread { deleteImportedModel(index) }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { modelPickerDialog?.dialog?.dismiss() }
        }
    }

    inner class UpdateDialogBridge {
        @JavascriptInterface
        fun onPageReady() {
            val info = currentRemoteUpdate ?: return
            val handle = updateDialog ?: return
            val version = JSONObject.quote(info.version)
            val log = JSONObject.quote(info.log)
            handle.webView.post {
                handle.webView.evaluateJavascript("window.renderUpdate && window.renderUpdate($version, $log);", null)
            }
        }

        @JavascriptInterface
        fun download() {
            runOnUiThread {
                val info = currentRemoteUpdate ?: return@runOnUiThread
                if (info.url.isBlank()) {
                    // 后台还没填更新地址：引导去群里拿安装包
                    Toast.makeText(this@MainActivity, "更新地址暂未配置，请加群获取", Toast.LENGTH_SHORT).show()
                    openQqGroup()
                    return@runOnUiThread
                }
                openExternalUrl(
                    url = info.url,
                    chooserTitle = "选择浏览器下载新版本",
                    notFoundMessage = "未找到可打开下载链接的应用",
                    failureMessage = "打开下载链接失败"
                )
            }
        }

        @JavascriptInterface
        fun qq() {
            runOnUiThread { openQqGroup() }
        }

        @JavascriptInterface
        fun tg() {
            runOnUiThread {
                openExternalUrl(
                    url = com.yolotouchhelp.aimbot.net.WeiyanConfig.TELEGRAM_URL,
                    chooserTitle = "选择打开方式",
                    notFoundMessage = "未找到可打开链接的应用",
                    failureMessage = "打开 Telegram 失败"
                )
            }
        }
    }

    inner class NoticeDialogBridge(private val text: String) {
        @JavascriptInterface
        fun onPageReady() {
            val handle = noticeDialog ?: return
            val quoted = JSONObject.quote(text)
            handle.webView.post {
                handle.webView.evaluateJavascript("window.renderNotice && window.renderNotice($quoted);", null)
            }
        }

        @JavascriptInterface
        fun qq() {
            runOnUiThread { openQqGroup() }
        }

        @JavascriptInterface
        fun tg() {
            runOnUiThread {
                openExternalUrl(
                    url = com.yolotouchhelp.aimbot.net.WeiyanConfig.TELEGRAM_URL,
                    chooserTitle = "选择打开方式",
                    notFoundMessage = "未找到可打开链接的应用",
                    failureMessage = "打开 Telegram 失败"
                )
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread {
                getSharedPreferences("weiyan", MODE_PRIVATE)
                    .edit()
                    .putString("notice_seen", text.hashCode().toString())
                    .apply()
                noticeDialog?.dialog?.dismiss()
                // 关掉公告、等它真正消失后再弹强制更新
                val update = pendingUpdateAfterNotice
                pendingUpdateAfterNotice = null
                if (update != null) {
                    android.os.Handler(mainLooper).postDelayed({ showRemoteUpdateDialog(update) }, 350)
                }
            }
        }
    }

    inner class DeviceInfoDialogBridge {
        @JavascriptInterface
        fun onPageReady() {
            runOnUiThread { syncDeviceInfoDialogState() }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { deviceInfoDialog?.dialog?.dismiss() }
        }
    }

    inner class AcknowledgementsDialogBridge {
        @JavascriptInterface
        fun close() {
            runOnUiThread { acknowledgementsDialog?.dialog?.dismiss() }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                openExternalUrl(
                    url = url,
                    chooserTitle = "选择浏览器打开链接",
                    notFoundMessage = "未找到可打开链接的应用",
                    failureMessage = "打开链接失败"
                )
            }
        }
    }
}

