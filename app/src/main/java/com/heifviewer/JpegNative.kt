package com.heifviewer

import android.graphics.Bitmap

/**
 * JPEG 后处理原生融合管线（libjpegfast.so）。
 *
 * 把「面积平均降采样 + 拉普拉斯锐化 + Ultra HDR 增益图合成」合成一趟多线程 C++ 计算，
 * 直接锁源/目标 Bitmap 像素读写，省掉 Kotlin 侧 3 遍整图读写与中间位图分配。
 * 数学与 [JpegImage] 里 Kotlin 版本逐项一致；库缺失或失败时调用方退回 Kotlin 实现。
 */
object JpegNative {

    val available: Boolean = runCatching { System.loadLibrary("jpegfast") }.isSuccess

    /**
     * 把 [src]（ARGB_8888）降采样到 [dstW]×[dstH]，可选锐化（[sharpenA]），可选按增益图合成，
     * 结果直接写进 [dst]（ARGB_8888 或 RGBA_F16，由目标位图配置决定输出格式）。
     *
     * @param gainMode 0 无增益；1 [gainInts]（ARGB 像素，红通道为增益）；2 [gainBytes]（单/4 字节布局）
     */
    @JvmStatic
    external fun process(
        src: Bitmap,
        dst: Bitmap,
        dstW: Int,
        dstH: Int,
        sharpenA: Float,
        gainMode: Int,
        gainInts: IntArray?,
        gainBytes: ByteArray?,
        gw: Int,
        gh: Int,
        gainStride: Int,
        gainBpp: Int,
        lutR: FloatArray?,
        lutG: FloatArray?,
        lutB: FloatArray?,
        srgb2lin: FloatArray?,
        liftW: FloatArray?,
        lin8: IntArray?,
        curveLut: FloatArray?,
        curveN: Int,
        curvePeak: Float,
        eps0: Float,
        epsH: Float,
        lift: Boolean,
        gOriginX: Float,
        gOriginY: Float,
        gScaleX: Float,
        gScaleY: Float,
        threads: Int
    ): Boolean
}