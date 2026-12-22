package com.heifviewer

import android.util.Log

/**
 * 单通道（chroma_format_idc = 0）HEVC 解码入口。
 *
 * 系统那套（ImageDecoder / BitmapFactory / MediaCodec 硬解和软解）都不认单通道 HEVC，
 * 所以这里来自带的最小 FFmpeg（libhevcmono.so，只开了 hevc 解码器）。
 */
object HevcMono {
    private const val TAG = "HevcMono"

    private val loadErr: String? = runCatching { System.loadLibrary("hevcmono") }
        .exceptionOrNull()
        ?.let { it.javaClass.simpleName + ": " + it.message }

    private val ready: Boolean = loadErr == null

    fun loadError(): String? = loadErr

    private external fun decodeTile(data: ByteArray, hintW: Int, hintH: Int): ByteArray?

    class Gray(val data: ByteArray, val w: Int, val h: Int)

    /** [annexB] 里要自带 VPS/SPS/PPS；返回实际解码尺寸的灰度数据 */
    var lastError: String? = null
        private set

    fun decode(annexB: ByteArray, hintW: Int, hintH: Int): Gray? {
        lastError = null
        if (!ready) { lastError = "库没加载 " + loadErr; return null }
        val r = runCatching { decodeTile(annexB, hintW, hintH) }
            .onFailure { lastError = it.javaClass.simpleName + ":" + it.message }
            .getOrNull() ?: run { if (lastError == null) lastError = "native 返回 null"; return null }
        if (r.size < 8) return null
        val w = (r[0].toInt() and 0xFF) or ((r[1].toInt() and 0xFF) shl 8) or
            ((r[2].toInt() and 0xFF) shl 16) or ((r[3].toInt() and 0xFF) shl 24)
        val h = (r[4].toInt() and 0xFF) or ((r[5].toInt() and 0xFF) shl 8) or
            ((r[6].toInt() and 0xFF) shl 16) or ((r[7].toInt() and 0xFF) shl 24)
        if (w <= 0 || h <= 0 || r.size < 8 + w * h) return null
        return Gray(r.copyOfRange(8, 8 + w * h), w, h)
    }
}
