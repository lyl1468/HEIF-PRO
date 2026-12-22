package com.heifviewer

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

/**
 * 设备屏幕能力检查（首次启动检查一次并落盘，装一次只查一次）。
 *
 * 判断口径：系统 Display 的 hdrCapabilities.supportedHdrTypes 非空，且峰值亮度 >= 800nit。
 * 只看 supportedHdrTypes 不够：不少 500nit 的 LCD 也会上报 HDR 类型（解码/tonemap 能力），
 * 但屏幕本身呈现不了 HDR 效果。不支持的设备整机默认按 SDR 播放，
 * 查看器里的 HDR 药丸仍然可点，但只吐 toast 说明，不真的切 HDR。
 */
object DeviceScreen {
    private const val PREFS = "device_screen"
    // v2：旧版只看 supportedHdrTypes 会把 500nit 的 LCD（realme Q3 5G）误判成支持 HDR，
    // 换 key 让已安装设备升级后自动重新探测一次
    private const val KEY_CHECKED = "hdr_checked_v2"
    private const val KEY_HDR = "hdr_supported_v2"

    /** 真正能呈现 HDR 效果的屏幕亮度门槛（nit）。中低端 LCD 常上报 HDR 类型但峰值只有 400~500nit */
    private const val MIN_HDR_NITS = 800f

    @Volatile
    private var cached: Boolean? = null

    fun hdrSupported(context: Context): Boolean {
        cached?.let { return it }
        val app = context.applicationContext
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_CHECKED, false)) {
            val v = sp.getBoolean(KEY_HDR, false)
            cached = v
            return v
        }
        val v = probeHdr(app)
        sp.edit().putBoolean(KEY_CHECKED, true).putBoolean(KEY_HDR, v).apply()
        cached = v
        return v
    }

    /** 只在首次安装启动时真正探一次 */
    private fun probeHdr(context: Context): Boolean = runCatching {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return@runCatching false
        val d = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching false
        val caps = d.hdrCapabilities ?: return@runCatching false
        if (caps.supportedHdrTypes?.isNotEmpty() != true) return@runCatching false
        caps.desiredMaxLuminance >= MIN_HDR_NITS
    }.getOrDefault(false)
}
