package com.heifviewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Gainmap
import android.net.Uri
import android.os.Build
import android.util.Log
import kotlin.math.pow

/**
 * Apple HEIC 查看器 GPU 实时合成：把 SDR 底图 + 转正增益图挂成平台 [Gainmap]，
 * 交给 HWUI/Skia 在绘制时按当前屏幕 headroom 实时合成 HDR，不再在 CPU 合成整张 RGBA_F16。
 *
 * - HDR 档：Bitmap 带 Gainmap 上屏，GPU 采样两张纹理完成 gain 公式；
 * - SDR 档：普通平台底图（不带 Gainmap）；
 * - 滤镜链路仍走原来的 CPU F16 锚定管线，不受这里影响。
 *
 * 仅 Android 14+（API 34，Gainmap API）启用；低版本由调用方回退原来的 CPU 合成。
 */
object AppleHdrGpu {
    private const val TAG = "AppleGpu"

    fun supported(): Boolean = Build.VERSION.SDK_INT >= 34

    /** 给整张底图挂上增益图；平台已自带 Gainmap（ISO 21496-1）时直接沿用平台的。 */
    fun attach(context: Context, uri: Uri, base: Bitmap, gp: AppleGain.Params, raw: IntArray?): Boolean {
        if (!supported() || base.isRecycled) return false
        if (runCatching { base.hasGainmap() && base.gainmap != null }.getOrDefault(false)) {
            Log.i(TAG, "沿用平台 Gainmap ${base.width}x${base.height}")
            return true
        }
        val rot = if (raw != null && raw.size > 8) raw[8] else 0
        val mirror = if (raw != null && raw.size > 9) raw[9] else 0
        val g = AppleGain.oriented(context, uri, gp, rot, mirror) ?: return false
        val gm = makeGainmap(g, gp) ?: return false
        return runCatching { base.setGainmap(gm); true }
            .onFailure { Log.w(TAG, "setGainmap 失败: ${it.javaClass.simpleName} ${it.message}") }
            .getOrDefault(false)
    }

    /** 1:1 补丁：按底图裁切区域从整张转正增益图里裁出对应一块，挂到补丁底图上。 */
    fun attachCrop(
        context: Context,
        uri: Uri,
        base: Bitmap,
        gp: AppleGain.Params,
        raw: IntArray?,
        srcX: Int, srcY: Int, srcW: Int, srcH: Int,
        srcFullW: Int, srcFullH: Int
    ): Boolean {
        if (!supported() || base.isRecycled) return false
        Log.i(TAG, "attachCrop base=${base.width}x${base.height} src=$srcX,$srcY ${srcW}x${srcH}/$srcFullW x $srcFullH")
        if (runCatching { base.hasGainmap() && base.gainmap != null }.getOrDefault(false)) return true
        if (srcFullW <= 0 || srcFullH <= 0 || srcW <= 0 || srcH <= 0) return false
        val rot = if (raw != null && raw.size > 8) raw[8] else 0
        val mirror = if (raw != null && raw.size > 9) raw[9] else 0
        val g = AppleGain.oriented(context, uri, gp, rot, mirror) ?: return false
        val gx = (srcX.toDouble() * g.width / srcFullW).toInt().coerceIn(0, maxOf(0, g.width - 1))
        val gy = (srcY.toDouble() * g.height / srcFullH).toInt().coerceIn(0, maxOf(0, g.height - 1))
        val gw = (srcW.toDouble() * g.width / srcFullW).toInt().coerceIn(1, g.width - gx)
        val gh = (srcH.toDouble() * g.height / srcFullH).toInt().coerceIn(1, g.height - gy)
        val crop = runCatching { Bitmap.createBitmap(g, gx, gy, gw, gh) }.onFailure {
            Log.w(TAG, "裁增益图失败 gx=$gx gy=$gy gw=$gw gh=$gh g=${g.width}x${g.height}: $it")
        }.getOrNull() ?: return false
        val gm = makeGainmap(crop, gp)
        if (gm == null) {
            Log.w(TAG, "补丁 Gainmap 构造为空 crop=${crop.width}x${crop.height}")
            if (crop !== g && !crop.isRecycled) crop.recycle()
            return false
        }
        val ok = runCatching { base.setGainmap(gm); true }.getOrDefault(false)
        if (!ok) {
            if (crop !== g && !crop.isRecycled) crop.recycle()
            Log.w(TAG, "补丁 setGainmap 失败")
        }
        return ok
    }

    /** 把源位图上的 Gainmap 复制一份给新位图（PhotoSurface 归一化补丁时用）。 */
    fun copyGainmap(src: Bitmap, dst: Bitmap): Boolean {
        if (!supported() || src.isRecycled || dst.isRecycled) return false
        val gm = runCatching { src.gainmap }.getOrNull() ?: return false
        // 共享 gainmapContents 位图即可：它只读、且不可变；参数另起一个 Gainmap 对象。
        val copy = runCatching {
            val n = Gainmap(gm, gm.gainmapContents)
            n.gainmapDirection = gm.gainmapDirection
            n.setRatioMin(gm.ratioMin[0], gm.ratioMin[1], gm.ratioMin[2])
            n.setRatioMax(gm.ratioMax[0], gm.ratioMax[1], gm.ratioMax[2])
            n.setGamma(gm.gamma[0], gm.gamma[1], gm.gamma[2])
            n.setEpsilonSdr(gm.epsilonSdr[0], gm.epsilonSdr[1], gm.epsilonSdr[2])
            n.setEpsilonHdr(gm.epsilonHdr[0], gm.epsilonHdr[1], gm.epsilonHdr[2])
            runCatching { n.displayRatioForFullHdr = gm.displayRatioForFullHdr }
            runCatching { n.minDisplayRatioForHdrTransition = gm.minDisplayRatioForHdrTransition }
            n
        }.getOrNull() ?: return false
        return runCatching { dst.setGainmap(copy); true }.getOrDefault(false)
    }

    private fun makeGainmap(g: Bitmap, p: AppleGain.Params): Gainmap? {
        return runCatching {
            val mn = 2.0.pow(p.minLog2.toDouble()).toFloat().coerceAtLeast(1e-4f)
            val mx = 2.0.pow(p.maxLog2.toDouble()).toFloat().coerceAtLeast(mn)
            val full = 2.0.pow(p.capMax.toDouble()).toFloat().coerceAtLeast(1f)
            val minR = 2.0.pow(p.capMin.toDouble()).toFloat().coerceAtLeast(1f)
            val gm = Gainmap(g)
            gm.gainmapDirection = Gainmap.GAINMAP_DIRECTION_SDR_TO_HDR
            gm.setRatioMin(mn, mn, mn)
            gm.setRatioMax(mx, mx, mx)
            gm.setGamma(p.gamma, p.gamma, p.gamma)
            gm.setEpsilonSdr(p.epsSdr, p.epsSdr, p.epsSdr)
            gm.setEpsilonHdr(p.epsHdr, p.epsHdr, p.epsHdr)
            gm.displayRatioForFullHdr = full
            gm.minDisplayRatioForHdrTransition = minR
            Log.i(TAG, "构造 Gainmap ${g.width}x${g.height} cfg=${g.config} " +
                "ratio=${mn}..${mx} gamma=${p.gamma} eps=${p.epsSdr}/${p.epsHdr} full=$full minR=$minR")
            gm
        }.onFailure { Log.w(TAG, "构造 Gainmap 失败: ${it.javaClass.simpleName} ${it.message}") }.getOrNull()
    }
}
