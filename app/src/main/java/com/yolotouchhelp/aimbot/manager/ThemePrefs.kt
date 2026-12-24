package com.yolotouchhelp.aimbot.manager

import android.content.Context

/**
 * 主题设置（壁纸与透明度）。默认使用内置壁纸，透明度 0.45 让卡片文字仍然清楚。
 */
object ThemePrefs {
    const val WALLPAPER_NONE = "none"
    const val WALLPAPER_BUILTIN = "builtin"
    const val WALLPAPER_CUSTOM = "custom"

    const val DEFAULT_SCRIM = 0.45f

    private const val PREFS = "theme_prefs"
    private const val KEY_WALLPAPER = "wallpaper"
    private const val KEY_SCRIM = "scrim"
    private const val KEY_SPLASH = "splash_enabled"
    private const val KEY_AD = "ad_enabled"
    private const val KEY_VOICE = "voice_enabled"
    private const val KEY_NOTICE = "notice_auto"

    fun wallpaper(context: Context): String =
        prefs(context).getString(KEY_WALLPAPER, WALLPAPER_BUILTIN) ?: WALLPAPER_BUILTIN

    fun setWallpaper(context: Context, value: String) {
        prefs(context).edit().putString(KEY_WALLPAPER, value).apply()
    }

    /** 0 = 完全透出壁纸，1 = 几乎盖住壁纸 */
    fun scrim(context: Context): Float =
        prefs(context).getFloat(KEY_SCRIM, DEFAULT_SCRIM).coerceIn(0f, 0.95f)

    fun setScrim(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_SCRIM, value.coerceIn(0f, 0.95f)).apply()
    }

    /** 启动页开关（默认开） */
    fun splashEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SPLASH, true)

    fun setSplashEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SPLASH, value).apply()
    }

    /** 公益广告开关（默认开） */
    fun adEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_AD, true)

    fun setAdEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AD, value).apply()
    }

    /** 公告自动弹出开关（默认开） */
    fun noticeAuto(context: Context): Boolean = prefs(context).getBoolean(KEY_NOTICE, true)

    fun setNoticeAuto(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTICE, value).apply()
    }

    /** 进入主页的语音提示开关（默认开） */
    fun voiceEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_VOICE, true)

    fun setVoiceEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE, value).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
