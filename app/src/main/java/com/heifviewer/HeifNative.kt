package com.heifviewer

import android.graphics.Bitmap

/**
 * 与 cpp/heif_jni.cpp 对应的 JNI 接口。
 */
object HeifNative {

    init {
        System.loadLibrary("heifviewer")
    }

    /**
     * 只解析容器，返回
     * [宽, 高, pixelFormat, profile, colorSpace, colorTrc, colorRange, bitDepth,
     *  irot, mirror, 预览宽, 预览高]
     * 失败返回 null，原因见 [lastError]。
     */
    external fun probe(fd: Int): IntArray?

    /**
     * 解码并缩放写入 bitmap（必须是 ARGB_8888），输出尺寸即 bitmap 尺寸。
     * 返回 0 表示成功，负数表示失败。
     */
    external fun decodeToBitmap(fd: Int, bitmap: Bitmap): Int

    /**
     * 解码并写入 RGBA_F16 bitmap（线性），用于 HDR 显示。
     * @param peak 峰值，单位是"多少个 203nit 参考白"（1.0 = SDR 白），
     *             由屏幕 HDR 余量换算，见 [HeifLoader.hdrPeak]。
     * @param fgamut true: 滤镜直通管线，直接输出线性 F-Gamut（BT.2020 原色）保留广色域；
     *               false: 普通查看，输出线性扩展 sRGB（BT.709 原色）。
     * 返回值同 [decodeToBitmap]。
     */
    external fun decodeToBitmapHdr(fd: Int, bitmap: Bitmap, peak: Float, fgamut: Boolean): Int

    /**
     * 局部解码：只解容器里 (srcX,srcY,srcW,srcH) 这一块，缩放到 bitmap 尺寸写出。
     * 放大到 1:1 看细节时用，不必为此解出整张 61MP。
     * 坐标是**容器坐标**（未经 irot 旋转），旋转的换算在 [HeifLoader.region] 里做。
     */
    external fun decodeRegion(fd: Int, bitmap: Bitmap, srcX: Int, srcY: Int,
                              srcW: Int, srcH: Int, hdr: Boolean, peak: Float,
                              onTile: Runnable?, workers: Int, fgamut: Boolean): Int

    /** 只解容器里的内嵌缩略图（SDR 8bit），用来先出一张低清。 */
    external fun decodePreview(fd: Int, bitmap: Bitmap): Int

    /**
     * 内嵌缩略图的 HDR 版本：写进 RGBA_F16，走和正式图完全相同的色调映射曲线，
     * 所以先出低清、再换全尺寸时亮度不会跳。
     */
    external fun decodePreviewHdr(fd: Int, bitmap: Bitmap, peak: Float, fgamut: Boolean): Int

    /** 专业元数据：每行 "S|分组标题" 或 "K|键|值"；解析失败返回 null。 */
    external fun metadata(fd: Int): Array<String>?

    external fun pixFmtName(fmt: Int): String

    external fun lastError(): String

    // ------------------------------------------------------------ 硬件解码探针
    // 只给 HwProbeActivity 用：判断这颗 SoC 的 HEVC 硬件解码器是否吃 4:2:2 10bit。

    /** hvcC 的原始字节，直接当 MediaCodec 的 csd-0 */
    external fun hvccBytes(fd: Int): ByteArray?

    /** [宽度, 高度, 列数, 行数, 图块宽, 图块高, 图块数] */
    external fun gridInfo(fd: Int): IntArray?

    /** 第 idx 块图块的原始 HEVC 码流 */
    external fun tileBytes(fd: Int, idx: Int): ByteArray?

    /** 调试用：强制指定软解线程数（0 = 自动） */
    external fun setDecodeThreads(n: Int)

    /**
     * 高清层图块缓存的落盘目录（传空串关闭）。
     *
     * 平移出旧范围要重解的图块，解完就把 10bit 平面落在这里；下次拖回来直接读盘，
     * 省掉 195~337ms 的熵解码。上限 300MB，超了按最久未用淘汰。
     */
    external fun setTileCacheDir(dir: String?)
}