package com.heifviewer.ui.viewer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * 拖动视频进度条时专用的逐帧解码器（MediaCodec 直出 Surface）。
 *
 * MediaPlayer 的 seek 只有“跳到关键帧”或“精确解码到目标”两种模式：
 *  - 只有关键帧 → 画面一格一格跳，不跟手；
 *  - 每次都精确 seek → 每次都要从 GOP 开头重新解码，延迟大、队列堆积。
 *
 * 这里用独立解码器连续解码：目标时间向前移动时顺着解码（拖得慢就是逐帧、拖得快就是快放），
 * 目标跳太远或往回拖才重新定位到前一个关键帧再解码到目标。
 * 解码器直接渲染到视频 Surface，HDR 元数据仍由解码器送给显示合成。
 * 初始化失败（比如竖拍旋转视频、设备不支持第二路硬解）会回调 onFailed，由 MotionPlayer 回退旧方案。
 */
internal class VideoScrubDecoder(
    private val context: Context,
    private val uri: Uri,
    private val surface: Surface,
    initialMs: Long,
    private val onFailed: () -> Unit
) {
    private val lock = Object()
    private val main = Handler(Looper.getMainLooper())
    private val failed = AtomicBoolean(false)

    @Volatile private var targetMs: Long = max(0L, initialMs)
    @Volatile private var running = true
    private var thread: Thread? = null

    fun start() {
        val t = Thread({ runLoop() }, "video-scrub-decode").apply { isDaemon = true }
        thread = t
        t.start()
    }

    fun setTarget(ms: Long) {
        targetMs = max(0L, ms)
        synchronized(lock) { lock.notifyAll() }
    }

    /** 停止解码并等线程完全退出，保证 Surface 已从 MediaCodec 断开后再交还 MediaPlayer */
    fun stop() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1500L) }
            if (t.isAlive) {
                t.interrupt()
                runCatching { t.join(300L) }
            }
        }
    }

    private fun fail() {
        if (!failed.compareAndSet(false, true)) return
        main.post { onFailed() }
    }

    private fun runLoop() {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            val ex = MediaExtractor()
            extractor = ex
            when (uri.scheme) {
                "file" -> ex.setDataSource(uri.path ?: throw IllegalStateException("empty path"))
                "content" -> ex.setDataSource(context, uri, null)
                else -> ex.setDataSource(uri.toString(), null)
            }
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) {
                fail()
                return
            }
            // 旋转视频交给 MediaPlayer 处理；MediaCodec 直出 Surface 不负责旋转
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
            } else 0
            if (rotation % 360 != 0) {
                fail()
                return
            }
            val mime = format.getString(MediaFormat.KEY_MIME) ?: run { fail(); return }
            val decoderName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            if (decoderName == null || isSoftwareDecoder(decoderName)) {
                fail()
                return
            }
            if (!running) return
            val c = MediaCodec.createByCodecName(decoderName)
            codec = c
            c.configure(format, surface, null, 0)
            if (!running) return
            c.start()
            if (!running) return
            ex.selectTrack(track)

            val frameRate = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .getOrDefault(30).coerceIn(1, 240)
            val frameDurUs = 1_000_000L / frameRate
            val tolUs = (frameDurUs / 2).coerceAtLeast(4_000L)
            val jumpUs = 1_000_000L   // 目标领先当前解码位置超过 1 秒时直接跳关键帧，别顺序追太久
            val info = MediaCodec.BufferInfo()

            var pendingIdx = -1
            var pendingPts = 0L
            var lastDecodedPts = Long.MIN_VALUE
            var lastRenderedPts = Long.MIN_VALUE
            var lastRenderWall = 0L
            var inputDone = false
            var eosDone = false

            // 往回拖时不能顺着解（解码器只能往前）：定位到前一个关键帧后往前解到目标，
            // 但中间帧一律不送显，只把“目标位置那一帧”送显一次，否则画面会先退到关键帧再往前冲，看起来抖。
            var backCapture = true
            var backTargetUs = max(0L, targetMs) * 1000L
            var heldIdx = -1
            var heldPts = 0L
            var firstFramePts = Long.MIN_VALUE

            var firstSeek = true
            fun seekTo(targetUs: Long) {
                if (pendingIdx >= 0) {
                    runCatching { c.releaseOutputBuffer(pendingIdx, false) }
                    pendingIdx = -1
                }
                if (heldIdx >= 0) {
                    runCatching { c.releaseOutputBuffer(heldIdx, false) }
                    heldIdx = -1
                }
                runCatching { ex.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) }
                if (!firstSeek) {
                    runCatching { c.flush() }
                    runCatching { c.start() }
                }
                firstSeek = false
                inputDone = false
                eosDone = false
                lastDecodedPts = Long.MIN_VALUE
                lastRenderedPts = Long.MIN_VALUE
                lastRenderWall = 0L
            }

            fun startBackwardCapture(targetUs: Long) {
                seekTo(targetUs)
                backTargetUs = targetUs
                backCapture = true
            }

            fun feedInput() {
                if (inputDone) return
                var fed = 0
                while (fed < 3 && running) {
                    val inIdx = c.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val ibuf = c.getInputBuffer(inIdx)
                    if (ibuf == null) {
                        c.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        break
                    }
                    val size = ex.readSampleData(ibuf, 0)
                    if (size < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                        break
                    }
                    val pts = ex.sampleTime
                    c.queueInputBuffer(inIdx, 0, size, pts, 0)
                    ex.advance()
                    fed++
                }
            }

            seekTo(backTargetUs)

            while (running) {
                val tgtUs = targetMs.coerceAtLeast(0L) * 1000L

                // 回拖取帧：中间帧不送显，只把目标帧送显一次，消除“退到关键帧再冲回来”的抖动
                if (backCapture) {
                    // 手指已经退得比本次取帧目标远很多：直接改追最新位置，别浪费时间解旧的
                    if (tgtUs < backTargetUs - jumpUs) {
                        seekTo(tgtUs)
                        backTargetUs = tgtUs
                    }
                    feedInput()
                    val outIdx = c.dequeueOutputBuffer(info, 2_000L)
                    when {
                        outIdx >= 0 -> {
                            val pts = info.presentationTimeUs
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (eos) eosDone = true
                            if (pts < 0) {
                                runCatching { c.releaseOutputBuffer(outIdx, false) }
                            } else if (pts <= backTargetUs + tolUs) {
                                lastDecodedPts = pts
                                if (heldIdx >= 0) runCatching { c.releaseOutputBuffer(heldIdx, false) }
                                if (eos) {
                                    runCatching { c.releaseOutputBuffer(outIdx, true) }
                                    heldIdx = -1
                                    lastRenderedPts = pts
                                    lastRenderWall = SystemClock.uptimeMillis()
                                    backCapture = false
                                } else {
                                    heldIdx = outIdx
                                    heldPts = pts
                                }
                            } else {
                                lastDecodedPts = pts
                                if (heldIdx >= 0) {
                                    runCatching { c.releaseOutputBuffer(heldIdx, true) }
                                    lastRenderedPts = heldPts
                                    lastRenderWall = SystemClock.uptimeMillis()
                                    heldIdx = -1
                                } else if (lastRenderedPts == Long.MIN_VALUE) {
                                    // 目标早于首帧（极端情况）：至少把首帧送显，避免黑屏
                                    firstFramePts = pts
                                    runCatching { c.releaseOutputBuffer(outIdx, true) }
                                    lastRenderedPts = pts
                                    lastRenderWall = SystemClock.uptimeMillis()
                                    if (eos) eosDone = true
                                    backCapture = false
                                    continue
                                }
                                if (!eos) {
                                    pendingIdx = outIdx
                                    pendingPts = pts
                                } else {
                                    runCatching { c.releaseOutputBuffer(outIdx, false) }
                                }
                                backCapture = false
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                        outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {}
                        else -> {
                            if (inputDone) synchronized(lock) { runCatching { lock.wait(2L) } }
                        }
                    }
                    continue
                }

                // 已经解出一帧，但它的时间还在目标前面：等手指走到它，或者回退
                if (pendingIdx >= 0) {
                    if (pendingPts <= tgtUs + tolUs) {
                        val now = SystemClock.uptimeMillis()
                        val farAhead = tgtUs - pendingPts > jumpUs
                        val near = tgtUs - pendingPts <= frameDurUs * 4
                        val render = !farAhead && (near || now - lastRenderWall >= 8L)
                        runCatching { c.releaseOutputBuffer(pendingIdx, render) }
                        if (render) {
                            lastRenderedPts = pendingPts
                            lastRenderWall = now
                        }
                        pendingIdx = -1
                        continue
                    }
                    val behindRendered = lastRenderedPts != Long.MIN_VALUE && tgtUs < lastRenderedPts - tolUs
                    val behindFirst = lastRenderedPts == Long.MIN_VALUE && tgtUs < pendingPts - tolUs
                    val beforeFirst = firstFramePts != Long.MIN_VALUE && tgtUs <= firstFramePts + tolUs
                    if ((behindRendered || behindFirst) && !beforeFirst) {
                        runCatching { c.releaseOutputBuffer(pendingIdx, false) }
                        pendingIdx = -1
                        startBackwardCapture(tgtUs)
                        continue
                    }
                    synchronized(lock) { runCatching { lock.wait(4L) } }
                    continue
                }

                // 往回拖了：取目标那一帧，不把中间帧闪出来
                if (lastRenderedPts != Long.MIN_VALUE && tgtUs < lastRenderedPts - tolUs &&
                    !(firstFramePts != Long.MIN_VALUE && tgtUs <= firstFramePts + tolUs)) {
                    startBackwardCapture(tgtUs)
                    continue
                }
                // 片尾已解完：只有往回拖才需要 seek，向前没有更多帧
                if (eosDone) {
                    synchronized(lock) { runCatching { lock.wait(4L) } }
                    continue
                }
                // 往前跳得很远：直接定位，避免为了追目标从头解几百帧
                if (lastDecodedPts != Long.MIN_VALUE && tgtUs > lastDecodedPts + jumpUs) {
                    seekTo(tgtUs)
                    continue
                }

                // 喂输入：一次尽量多喂几帧，保持解码管线有活干
                feedInput()

                val outIdx = c.dequeueOutputBuffer(info, 2_000L)
                when {
                    outIdx >= 0 -> {
                        val pts = info.presentationTimeUs
                        lastDecodedPts = pts
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eosDone = true
                        if (pts > tgtUs + tolUs && !eosDone) {
                            pendingIdx = outIdx
                            pendingPts = pts
                        } else if (pts >= 0 && pts <= tgtUs + tolUs) {
                            val now = SystemClock.uptimeMillis()
                            val farBehind = tgtUs - pts > jumpUs
                            val near = tgtUs - pts <= frameDurUs * 4
                            val render = !farBehind && (near || now - lastRenderWall >= 8L)
                            runCatching { c.releaseOutputBuffer(outIdx, render) }
                            if (render) {
                                lastRenderedPts = pts
                                lastRenderWall = now
                            }
                        } else {
                            runCatching { c.releaseOutputBuffer(outIdx, false) }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                    outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {}
                    else -> {
                        if (inputDone) synchronized(lock) { runCatching { lock.wait(2L) } }
                    }
                }
            }
        } catch (_: Throwable) {
            if (running) fail()
        } finally {
            running = false
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            extractor?.let { runCatching { it.release() } }
        }
    }

    private fun isSoftwareDecoder(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("c2.android.") || n.startsWith("c2.google.") ||
            n.startsWith("omx.google.") || n.startsWith("omx.android") ||
            n.contains(".sw.") || n.contains("ffmpeg")
    }
}
