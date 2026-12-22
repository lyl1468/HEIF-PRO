package com.heifviewer.ui.viewer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 苹果实况（HEIC + 同名 .mov）的音频轨在较新系统里是未压缩 Linear PCM（'lpcm'，16bit signed LE）。
 *
 * Android 的 MediaPlayer 能正常播这条 .mov 的 HEVC 画面，却识别/解码不了这种 QuickTime
 * 'lpcm' 音轨 —— 结果是视频照动，但完全没声音（日志里连 AudioTrack 都不会建）。
 *
 * 这里直接按 mov 的 sample table（stsc / stsz / stco）把 16bit PCM 抽出来，交给
 * [MotionPlayer] 用一条 MODE_STATIC 的 AudioTrack 和视频同时起播：
 * 数据量只有几十到几百 KB，整段一次写进静态缓冲，按下即出声，也能随时暂停/重播。
 *
 * 非 PCM 音轨（AAC 等）返回 null，继续走 MediaPlayer 原生音频，不做任何改动。
 */
class PcmAudio private constructor(
    val sampleRate: Int,
    val channels: Int,
    val pcm: ByteArray
) {

    /** 建一条装好整段 PCM 的静态 AudioTrack；失败返回 null（调用方退回无声，不崩） */
    fun createTrack(): AudioTrack? {
        val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val bufSize = (pcm.size + 3) and 3.inv()
        val t = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(chMask)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        }.getOrNull() ?: return null
        val wrote = runCatching { t.write(pcm, 0, pcm.size) }.getOrDefault(-1)
        if (wrote < 0) {
            runCatching { t.release() }
            return null
        }
        return t
    }

    companion object {
        /** 按 (路径|大小|修改时间) 缓存：同一段实况反复预载不重复解析 */
        private val cache = HashMap<String, PcmAudio?>()

        fun load(context: Context, uri: Uri): PcmAudio? {
            if (uri.scheme != "file") return null
            val path = uri.path ?: return null
            val f = File(path)
            if (!f.isFile) return null
            val len = f.length()
            if (len < 32 || len > 512L * 1024 * 1024) return null
            val key = path + "|" + len + "|" + f.lastModified()
            synchronized(cache) {
                if (cache.containsKey(key)) return cache[key]
            }
            val res = runCatching { parse(f, len) }.getOrNull()
            synchronized(cache) {
                if (cache.size > 64) cache.clear()
                cache[key] = res
            }
            return res
        }

        private class Box(val type: String, val payloadStart: Long, val end: Long)

        private fun boxes(raf: RandomAccessFile, start: Long, end: Long): List<Box> {
            val out = ArrayList<Box>()
            var pos = start
            val hdr = ByteArray(16)
            while (pos + 8 <= end) {
                raf.seek(pos)
                raf.readFully(hdr, 0, 8)
                var size = u32(hdr, 0).toLong()
                val type = String(hdr, 4, 4, Charsets.US_ASCII)
                var payload = pos + 8
                if (size == 1L) {
                    if (pos + 16 > end) break
                    raf.readFully(hdr, 8, 8)
                    size = u64(hdr, 8)
                    payload = pos + 16
                } else if (size == 0L) {
                    size = end - pos
                }
                if (size < (payload - pos) || pos + size > end) break
                out.add(Box(type, payload, pos + size))
                pos += size
            }
            return out
        }

        private fun child(raf: RandomAccessFile, start: Long, end: Long, type: String): Box? =
            boxes(raf, start, end).firstOrNull { it.type == type }

        private fun readAll(raf: RandomAccessFile, b: Box): ByteArray {
            val n = (b.end - b.payloadStart).toLong()
            if (n <= 0 || n > 16L * 1024 * 1024) return ByteArray(0)
            val buf = ByteArray(n.toInt())
            raf.seek(b.payloadStart)
            raf.readFully(buf)
            return buf
        }

        private fun parse(file: File, fileLen: Long): PcmAudio? {
            RandomAccessFile(file, "r").use { raf ->
                val moov = boxes(raf, 0, fileLen).firstOrNull { it.type == "moov" } ?: return null
                for (top in boxes(raf, moov.payloadStart, moov.end)) {
                    if (top.type != "trak") continue
                    parseTrak(raf, top.payloadStart, top.end, fileLen)?.let { return it }
                }
            }
            return null
        }

        private fun parseTrak(raf: RandomAccessFile, start: Long, end: Long, fileLen: Long): PcmAudio? {
            val mdia = child(raf, start, end, "mdia") ?: return null
            val hdlr = child(raf, mdia.payloadStart, mdia.end, "hdlr") ?: return null
            val hb = readAll(raf, hdlr)
            if (hb.size < 12 || String(hb, 8, 4, Charsets.US_ASCII) != "soun") return null
            val minf = child(raf, mdia.payloadStart, mdia.end, "minf") ?: return null
            val stbl = child(raf, minf.payloadStart, minf.end, "stbl") ?: return null
            val stsd = child(raf, stbl.payloadStart, stbl.end, "stsd") ?: return null
            val fmt = parseSoundFormat(readAll(raf, stsd)) ?: return null

            val stscBox = child(raf, stbl.payloadStart, stbl.end, "stsc") ?: return null
            val stszBox = child(raf, stbl.payloadStart, stbl.end, "stsz") ?: return null
            val stcoBox = child(raf, stbl.payloadStart, stbl.end, "stco")
                ?: child(raf, stbl.payloadStart, stbl.end, "co64") ?: return null

            // stsc: first_chunk, samples_per_chunk, sample_description_index
            val sc = readAll(raf, stscBox)
            if (sc.size < 8) return null
            val scN = u32(sc, 4)
            if (scN <= 0 || sc.size < 8 + scN * 12) return null
            val scFirst = IntArray(scN) { u32(sc, 8 + it * 12) }
            val scPer = IntArray(scN) { u32(sc, 8 + it * 12 + 4) }

            // stsz: sample_size, sample_count [+ 每样本大小]
            val sz = readAll(raf, stszBox)
            if (sz.size < 12) return null
            val fixedSize = u32(sz, 4)
            val sampleCount = u32(sz, 8)
            if (sampleCount <= 0 || sampleCount > 48_000 * 120) return null
            var sizes: IntArray? = null
            if (fixedSize == 0) {
                if (sz.size < 12 + sampleCount * 4L) return null
                sizes = IntArray(sampleCount) { u32(sz, 12 + it * 4) }
            }

            // stco / co64: chunk offsets
            val co = readAll(raf, stcoBox)
            if (co.size < 8) return null
            val chunkN = u32(co, 4)
            if (chunkN <= 0 || chunkN > 200_000) return null
            val co64 = stcoBox.type == "co64"
            if (co.size < 8L + chunkN * (if (co64) 8L else 4L)) return null
            val offsets = LongArray(chunkN) {
                if (co64) u64(co, 8 + it * 8) else u32(co, 8 + it * 4).toLong()
            }

            val maxBytes = 64 * 1024 * 1024
            val out = ByteArrayOutputStream()
            var sampleIdx = 0
            var scIdx = 0
            val err = runCatching {
                for (c in 0 until chunkN) {
                    if (sampleIdx >= sampleCount) break
                    while (scIdx + 1 < scN && scFirst[scIdx + 1] <= c + 1) scIdx++
                    val want = scPer[scIdx].toLong().coerceAtLeast(0)
                    val count = minOf(want, (sampleCount - sampleIdx).toLong()).toInt()
                    if (count <= 0) continue
                    val base = offsets[c]
                    if (base < 0 || base >= fileLen) throw IllegalStateException("bad offset")
                    if (fixedSize > 0) {
                        val bytes = count.toLong() * fixedSize
                        if (bytes > maxBytes || base + bytes > fileLen || out.size() + bytes > maxBytes) {
                            throw IllegalStateException("too big")
                        }
                        val buf = ByteArray(bytes.toInt())
                        raf.seek(base)
                        raf.readFully(buf)
                        out.write(buf)
                        sampleIdx += count
                    } else {
                        var pos = base
                        val arr = sizes ?: throw IllegalStateException("no sizes")
                        for (i in 0 until count) {
                            val n = arr[sampleIdx]
                            if (n < 0 || n > 1024 * 1024 || pos + n > fileLen || out.size() + n > maxBytes) {
                                throw IllegalStateException("bad sample")
                            }
                            val buf = ByteArray(n)
                            raf.seek(pos)
                            raf.readFully(buf)
                            out.write(buf)
                            pos += n
                            sampleIdx++
                        }
                    }
                }
            }
            if (err.isFailure) return null
            val bytes = out.toByteArray()
            if (bytes.size < 32) return null
            if (fmt.bigEndian) {
                var i = 0
                while (i + 1 < bytes.size) {
                    val t = bytes[i]
                    bytes[i] = bytes[i + 1]
                    bytes[i + 1] = t
                    i += 2
                }
            }
            return PcmAudio(fmt.sampleRate, fmt.channels, bytes)
        }

        private class SoundFormat(
            val sampleRate: Int,
            val channels: Int,
            val bigEndian: Boolean
        )

        /** stsd 里的第一条音频采样条目：只认 16bit 整型 PCM（苹果实况的 lpcm / QuickTime sowt、twos） */
        private fun parseSoundFormat(d: ByteArray): SoundFormat? {
            if (d.size < 28) return null
            val entryCount = u32(d, 4)
            var off = 8
            for (i in 0 until entryCount) {
                if (off + 8 > d.size) break
                val esz = u32(d, off)
                if (esz < 8 || off + esz > d.size) break
                val fourcc = String(d, off + 4, 4, Charsets.US_ASCII)
                val p = d.copyOfRange(off + 8, off + esz)
                if (p.size >= 8) {
                    val version = u16(p, 8)
                    if (fourcc == "lpcm") {
                        if (version == 2 && p.size >= 64) {
                            val sr = ByteBuffer.wrap(p, 32, 8).order(ByteOrder.BIG_ENDIAN).double.toInt()
                            val ch = i32(p, 40)
                            val bits = i32(p, 48)
                            val flags = i32(p, 52)
                            val bpp = i32(p, 56)
                            // bit0 浮点、bit1 大端；要求 16bit 整型、1~2 声道
                            if (bits == 16 && (flags and 1) == 0 && ch in 1..2 &&
                                bpp == ch * 2 && sr in 8000..192000
                            ) {
                                return SoundFormat(sr, ch, (flags and 2) != 0)
                            }
                        }
                    } else if ((fourcc == "sowt" || fourcc == "twos") && p.size >= 28) {
                        val ch = u16(p, 16)
                        val bits = u16(p, 18)
                        val sr = u32(p, 24) ushr 16
                        if (bits == 16 && ch in 1..2 && sr in 8000..192000) {
                            return SoundFormat(sr, ch, fourcc == "twos")
                        }
                    }
                }
                off += esz
            }
            return null
        }

        private fun u16(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

        private fun u32(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

        private fun i32(b: ByteArray, o: Int): Int = u32(b, o)

        private fun u64(b: ByteArray, o: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
            return v
        }
    }
}