package com.heifviewer.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import com.heifviewer.HeifLoader
import com.heifviewer.HeifNative

/**
 * 解码自测：给 adb 一个"把这条 URI 从每一级解码都走一遍，并把结果写进 logcat"的入口。
 *
 * 只活在 debuggable 包里。真机上出了问题没法一步步断点，就只能靠这个：
 * 容器探测、预览、全图、平台解码各跑一次，把尺寸、耗时、平均亮度、黑帧判定全打出来。
 * 四条路径里哪一条出黑，一眼就能看出来。
 */
object DecoderSelfTest {

    private const val TAG = "SelfTest"

    /** JPEG 局部解码路径对比：BitmapRegionDecoder（带/不带 opts）、ImageDecoder.setCrop、整图降采样裁切 */
    fun jpegRegion(context: Context, uri: Uri) {
        Thread {
            log("=== jpegRegion $uri")
            val stream = runCatching { HeifLoader.openFd(context, uri) }.getOrNull()
            if (stream == null) { log("openFd FAIL"); return@Thread }
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            stream.use { fd ->
                android.graphics.BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, bounds)
            }
            log("bounds=${bounds.outWidth}x${bounds.outHeight} mime=${bounds.outMimeType}")
            val rect = android.graphics.Rect(3000, 1500, 4680, 3200)   // 1680x1700 的一块，1:1 尺寸
            // 1) BitmapRegionDecoder + inSampleSize
            runCatching {
                val pfd = HeifLoader.openFd(context, uri)!!
                pfd.use { fd ->
                    val dec = android.graphics.BitmapRegionDecoder.newInstance(fd.fileDescriptor, false)
                    val t = System.currentTimeMillis()
                    val b = dec.decodeRegion(rect, android.graphics.BitmapFactory.Options().apply { inSampleSize = 1 })
                    log("A BRD+opts: ${b?.width}x${b?.height} ${System.currentTimeMillis()-t}ms")
                    dec.recycle()
                }
            }.onFailure { log("A BRD+opts FAIL: " + it.javaClass.simpleName + " / " + it.message) }
            // 2) BitmapRegionDecoder 不带 opts
            runCatching {
                val pfd = HeifLoader.openFd(context, uri)!!
                pfd.use { fd ->
                    val dec = android.graphics.BitmapRegionDecoder.newInstance(fd.fileDescriptor, false)
                    val t = System.currentTimeMillis()
                    val b = dec.decodeRegion(rect, null)
                    log("B BRD plain: ${b?.width}x${b?.height} ${System.currentTimeMillis()-t}ms")
                    dec.recycle()
                }
            }.onFailure { log("B BRD plain FAIL: " + it.javaClass.simpleName + " / " + it.message) }
            // 3) ImageDecoder.setCrop + setTargetSize
            runCatching {
                val src = ImageDecoder.createSource(context.contentResolver, uri)
                val t = System.currentTimeMillis()
                val b = ImageDecoder.decodeBitmap(src) { d, info, _ ->
                    log("C info.size=${info.size}")
                    d.setCrop(android.graphics.Rect(3000, 1500, 4680, 3200))
                    d.setTargetSize(1680, 1700)
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    d.isMutableRequired = false
                }
                log("C ImageDecoder crop: ${b.width}x${b.height} ${System.currentTimeMillis()-t}ms")
                dump(context, b, "jpeg_region_c")
            }.onFailure { log("C ImageDecoder FAIL: " + it.javaClass.simpleName + " / " + it.message) }
            // 2b) 用 App 里实际下发的那块矩形再来一次
            runCatching {
                val pfd = HeifLoader.openFd(context, uri)!!
                pfd.use { fd ->
                    val dec = android.graphics.BitmapRegionDecoder.newInstance(fd.fileDescriptor, false)
                    val t = System.currentTimeMillis()
                    val b = dec.decodeRegion(android.graphics.Rect(0, 0, 1869, 2803),
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = 1 })
                    log("B2 BRD appRect: ${b?.width}x${b?.height} ${System.currentTimeMillis()-t}ms")
                    dec.recycle()
                }
            }.onFailure { log("B2 BRD appRect FAIL: " + it.javaClass.simpleName + " / " + it.message) }
            // 3b) 直接走 App 的 JpegImage.decodeRegion
            runCatching {
                val t = System.currentTimeMillis()
                val b = com.heifviewer.JpegImage.decodeRegion(context, uri, 0, 0, 1869, 2803, 1869, 2803, false, 1f)
                log("E JpegImage.decodeRegion: ${b?.width}x${b?.height} ${System.currentTimeMillis()-t}ms")
            }.onFailure { log("E JpegImage.decodeRegion FAIL: " + it.javaClass.simpleName + " / " + it.message, it) }
            // 4) 整图解码后裁切（兜底）
            runCatching {
                val t = System.currentTimeMillis()
                val full = HeifLoader.decode(context, uri, 0)?.bitmap
                log("D full decode: ${full?.width}x${full?.height} ${System.currentTimeMillis()-t}ms")
                full?.recycle()
            }.onFailure { log("D full FAIL: " + it.javaClass.simpleName + " / " + it.message) }
        }.start()
    }

    fun run(context: Context, uri: Uri) {
        Thread {
            log("=== $uri")
            val isJpeg = runCatching { com.heifviewer.JpegImage.isJpeg(context, uri) }.getOrDefault(false)
            log("isJpeg=$isJpeg isVideo=${PhotoLibrary.isVideoUri(context, uri)}")

            // 1) 容器探测
            val pfd = HeifLoader.openFd(context, uri)
            if (pfd == null) {
                log("probe: 打不开文件")
            } else {
                pfd.use { fd ->
                    val raw = HeifNative.probe(fd.fd)
                    if (raw == null) {
                        log("probe: FAIL err=${HeifNative.lastError()}")
                    } else {
                        log("probe: w=${raw[0]} h=${raw[1]} fmt=${HeifNative.pixFmtName(raw[2])} " +
                            "profile=${raw[3]} cs=${raw[4]} trc=${raw[5]} range=${raw[6]} " +
                            "bit=${raw[7]} irot=${if (raw.size > 8) raw[8] else -1} " +
                            "mirror=${if (raw.size > 9) raw[9] else -1} " +
                            "pv=${if (raw.size > 11) "${raw[10]}x${raw[11]}" else "-"}")
                    }
                }
                pfd.close()
            }

            // 2) 预览（内嵌缩略图）
            val t0 = System.currentTimeMillis()
            val pv = runCatching { HeifLoader.decodePreview(context, uri) }.getOrNull()
            if (pv == null) log("preview: FAIL") else {
                log("preview: ${pv.bitmap.width}x${pv.bitmap.height} ${System.currentTimeMillis() - t0}ms ${stats(pv.bitmap)}")
                dump(context, pv.bitmap, "preview")
                pv.bitmap.recycle()
            }

            // 3) 全图（走各格式正式管线）
            val t1 = System.currentTimeMillis()
            val full = runCatching { HeifLoader.decode(context, uri, 0) }.getOrNull()
            if (full == null) log("full: FAIL") else {
                log("full: ${full.bitmap.width}x${full.bitmap.height} ${System.currentTimeMillis() - t1}ms ${stats(full.bitmap)}")
                dump(context, full.bitmap, "full")
                full.bitmap.recycle()
            }

            // 4) 平台解码（Android 自己的 HEIF/JPEG 解码器，验"是不是只有我们这条线坏了"）
            val t2 = System.currentTimeMillis()
            val plat = runCatching {
                val src = ImageDecoder.createSource(context.contentResolver, uri)
                ImageDecoder.decodeBitmap(src) { d, _, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    d.isMutableRequired = false
                }
            }.getOrNull()
            if (plat == null) log("platform: FAIL") else {
                log("platform: ${plat.width}x${plat.height} ${System.currentTimeMillis() - t2}ms ${stats(plat)}")
                dump(context, plat, "platform")
                plat.recycle()
            }
            log("=== done")
        }.start()
    }

    /** 平均亮度 / 最大亮度 / 是否整张全黑 —— "解出来是黑的"和"解失败"是两码事 */
    private fun stats(bmp: Bitmap): String {
        val w = minOf(bmp.width, 96)
        val h = minOf(bmp.height, 96)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        var sum = 0L
        var max = 0
        var nonBlack = 0
        for (y in 0 until h) for (x in 0 until w) {
            val c = small.getPixel(x, y)
            val l = ((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
            sum += l
            if (l > max) max = l
            if (l > 8) nonBlack++
        }
        val n = (w * h).toFloat()
        if (small !== bmp) small.recycle()
        return "avg=${"%.1f".format(sum / n)} max=$max lit=${"%.0f".format(nonBlack / n * 100)}% " +
            "alpha≠255=${alphaBad(bmp)}"
    }

    private fun alphaBad(bmp: Bitmap): String {
        var bad = 0
        val stepX = maxOf(1, bmp.width / 48)
        val stepY = maxOf(1, bmp.height / 48)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                if (bmp.getPixel(x, y) ushr 24 != 0xFF) bad++
                x += stepX
            }
            y += stepY
        }
        return bad.toString()
    }

    /** 把某一路的结果落成 jpg 放在 cache 里，方便 adb 拉出来直接看 */
    private fun dump(context: Context, bmp: Bitmap, tag: String) {
        runCatching {
            val f = java.io.File(context.cacheDir, "selftest_$tag.jpg")
            java.io.FileOutputStream(f).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            log("dump: ${'$'}{f.absolutePath}")
        }
    }

    private fun log(s: String, t: Throwable? = null) {
        if (t == null) Log.i(TAG, s) else Log.i(TAG, s, t)
    }
}
