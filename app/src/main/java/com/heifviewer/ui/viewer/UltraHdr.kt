package com.heifviewer.ui.viewer

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Ultra HDR JPEG 写出：主图 JPEG（SDR 底图）+ 附加增益图 JPEG。
 *
 * 结构对齐 Android 官方 Ultra HDR 规范 / DJI 真机文件：
 * - 主图 APP1 XMP：hdrgm:Version + GContainer Directory（Primary + GainMap + Length）
 * - 增益图 JPEG 自带 APP1 XMP：GainMapMin / GainMapMax / Gamma / OffsetSDR / OffsetHDR /
 *   HDRCapacityMin / HDRCapacityMax / BaseRenditionIsHDR
 * - 增益图 JPEG 直接追加在主图 EOI 之后
 */
object UltraHdr {

    private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    fun encode(base: Bitmap, gain: Bitmap, gainMaxLog: Float): ByteArray? {
        val mainRaw = compress(base, 95) ?: return null
        val gainRaw = compress(gain, 88) ?: return null
        val maxLog = gainMaxLog.coerceAtLeast(0.01f)
        val gainXmp = gainMapXmp(maxLog)
        val gainJpeg = insertXmp(gainRaw, gainXmp) ?: return null
        val mainXmp = primaryXmp(gainJpeg.size)
        val mainWithXmp = insertXmp(mainRaw, mainXmp) ?: return null
        val xmpAdded = mainWithXmp.size - mainRaw.size
        // MPF TIFF 固定 94 字节（4 条 IFD + 2 条 16 字节 MPEntry），APP2 段总长 = 8 + 94
        val tiffLen = 94
        val mpfSegLen = 8 + tiffLen
        val primarySize = mainWithXmp.size + mpfSegLen
        val gainOffset = primarySize - (2 + xmpAdded + 8)
        val mpf = buildMpf(primarySize, gainJpeg.size, gainOffset) ?: return null
        // MPF 紧跟主图 XMP 之后：SOI + APP1 XMP + APP2 MPF + 其余主图
        val mpfAt = 2 + xmpAdded
        val mainJpeg = ByteArray(primarySize).also {
            System.arraycopy(mainWithXmp, 0, it, 0, mpfAt)
            System.arraycopy(mpf, 0, it, mpfAt, mpf.size)
            System.arraycopy(mainWithXmp, mpfAt, it, mpfAt + mpf.size, mainWithXmp.size - mpfAt)
        }
        return ByteArray(mainJpeg.size + gainJpeg.size).also {
            System.arraycopy(mainJpeg, 0, it, 0, mainJpeg.size)
            System.arraycopy(gainJpeg, 0, it, mainJpeg.size, gainJpeg.size)
        }
    }

    /** CIPA MPF（APP2）：主图 + 增益图两个 JPEG 条目，偏移相对 MPF TIFF 头 */
    private fun buildMpf(primarySize: Int, gainSize: Int, gainOffset: Int): ByteArray? {
        val tiffLen = 94
        val tiff = java.nio.ByteBuffer.allocate(tiffLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        // TIFF 头
        tiff.put('I'.code.toByte()); tiff.put('I'.code.toByte())
        tiff.putShort(42.toShort())
        tiff.putInt(8)
        // IFD0：4 条
        tiff.putShort(4)
        // B000 MPFVersion: UNDEFINED 4 = "0100"
        tiff.putShort(0xB000.toShort()); tiff.putShort(7); tiff.putInt(4)
        tiff.put("0100".toByteArray(Charsets.US_ASCII))
        // B001 NumberOfImages: LONG 2
        tiff.putShort(0xB001.toShort()); tiff.putShort(4); tiff.putInt(1); tiff.putInt(2)
        // B002 MPEntry: UNDEFINED 32，数据偏移 = 8 + 2 + 4*12 + 4 = 62
        val mpEntryOff = 8 + 2 + 4 * 12 + 4
        tiff.putShort(0xB002.toShort()); tiff.putShort(7); tiff.putInt(32); tiff.putInt(mpEntryOff)
        // B004 TotalFrames: LONG 1
        tiff.putShort(0xB004.toShort()); tiff.putShort(4); tiff.putInt(1); tiff.putInt(1)
        // Next IFD = 0
        tiff.putInt(0)
        // MPEntry 1：主图（代表图 + Baseline MP Primary）
        tiff.putInt(0x20030000)
        tiff.putInt(primarySize)
        tiff.putInt(0)
        tiff.putInt(0)
        // MPEntry 2：增益图（Gain Map Image）
        tiff.putInt(0x00050000)
        tiff.putInt(gainSize)
        tiff.putInt(gainOffset)
        tiff.putInt(0)
        val body = tiff.array()
        if (body.size != tiffLen) return null
        val payloadLen = 4 + tiffLen
        val segLen = payloadLen + 2
        val out = ByteArray(2 + segLen)
        out[0] = 0xFF.toByte(); out[1] = 0xE2.toByte()
        out[2] = ((segLen shr 8) and 0xFF).toByte()
        out[3] = (segLen and 0xFF).toByte()
        System.arraycopy("MPF\u0000".toByteArray(Charsets.US_ASCII), 0, out, 4, 4)
        System.arraycopy(body, 0, out, 8, tiffLen)
        return out
    }

    private fun compress(bmp: Bitmap, quality: Int): ByteArray? = runCatching {
        val bo = ByteArrayOutputStream()
        if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bo)) null else bo.toByteArray()
    }.getOrNull()

    private fun primaryXmp(gainLength: Int): String =
        "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
            " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            "  <rdf:Description rdf:about=\"\"\n" +
            "    xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n" +
            "    xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n" +
            "    xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\"\n" +
            "   hdrgm:Version=\"1.0\">\n" +
            "   <Container:Directory>\n" +
            "    <rdf:Seq>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Semantic=\"Primary\" Item:Mime=\"image/jpeg\"/>\n" +
            "     </rdf:li>\n" +
            "     <rdf:li rdf:parseType=\"Resource\">\n" +
            "      <Container:Item Item:Semantic=\"GainMap\" Item:Mime=\"image/jpeg\" Item:Length=\"$gainLength\"/>\n" +
            "     </rdf:li>\n" +
            "    </rdf:Seq>\n" +
            "   </Container:Directory>\n" +
            "  </rdf:Description>\n" +
            " </rdf:RDF>\n" +
            "</x:xmpmeta>\n" +
            "<?xpacket end=\"w\"?>"

    private fun gainMapXmp(maxLog: Float): String {
        val s = String.format(Locale.US, "%.6f", maxLog)
        return "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n" +
            " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n" +
            "  <rdf:Description rdf:about=\"\"\n" +
            "    xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\"\n" +
            "   hdrgm:Version=\"1.0\"\n" +
            "   hdrgm:GainMapMin=\"0.000000\"\n" +
            "   hdrgm:GainMapMax=\"$s\"\n" +
            "   hdrgm:Gamma=\"1.000000\"\n" +
            "   hdrgm:OffsetSDR=\"0.015625\"\n" +
            "   hdrgm:OffsetHDR=\"0.015625\"\n" +
            "   hdrgm:HDRCapacityMin=\"0.000000\"\n" +
            "   hdrgm:HDRCapacityMax=\"$s\"\n" +
            "   hdrgm:BaseRenditionIsHDR=\"False\"\n" +
            "  />\n" +
            " </rdf:RDF>\n" +
            "</x:xmpmeta>\n" +
            "<?xpacket end=\"w\"?>"
    }

    /** 在 SOI 之后插入一个 APP1(XMP) 段 */
    private fun insertXmp(jpeg: ByteArray, xml: String): ByteArray? {
        if (jpeg.size < 2 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
        val hdr = XMP_HEADER.toByteArray(Charsets.US_ASCII)
        val body = xml.toByteArray(Charsets.UTF_8)
        val segLen = 2 + hdr.size + body.size
        if (segLen > 65535) return null
        val out = ByteArray(jpeg.size + 2 + segLen)
        out[0] = 0xFF.toByte(); out[1] = 0xD8.toByte()
        out[2] = 0xFF.toByte(); out[3] = 0xE1.toByte()
        out[4] = ((segLen shr 8) and 0xFF).toByte()
        out[5] = (segLen and 0xFF).toByte()
        System.arraycopy(hdr, 0, out, 6, hdr.size)
        System.arraycopy(body, 0, out, 6 + hdr.size, body.size)
        System.arraycopy(jpeg, 2, out, 4 + segLen, jpeg.size - 2)
        return out
    }
}