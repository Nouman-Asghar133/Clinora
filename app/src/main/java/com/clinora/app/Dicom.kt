package com.clinora.app

/** One picture from a DICOM file: 8-bit pixels (1 channel grey or 3 channels RGB), or a JPEG to decode. */
class DicomFrame(val w: Int, val h: Int, val pixels: ByteArray?, val channels: Int, val jpeg: ByteArray?)
class DicomResult(val frames: List<DicomFrame>, val note: String?)
class DicomUnsupported(message: String) : Exception(message)

/** Reads the common DICOM files: uncompressed (explicit or implicit VR, little endian) and baseline JPEG. */
object Dicom {
    fun isDicom(b: ByteArray) = b.size > 132 && String(b, 128, 4, Charsets.ISO_8859_1) == "DICM"

    private class Tags {
        var rows = 0; var cols = 0; var samples = 1; var bitsAlloc = 8; var bitsStored = 8; var pixelRep = 0; var planar = 0
        var frames = 1; var photo = "MONOCHROME2"; var slope = 1.0; var intercept = 0.0
        var wc: Double? = null; var ww: Double? = null
        var pixelStart = -1; var pixelLen = -1L
    }

    private val LONG_VR = setOf("OB", "OW", "OF", "SQ", "UT", "UN", "OD", "OL", "UC", "UR", "OV", "SV", "UV")

    private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8)
    private fun u32(b: ByteArray, p: Int) = (u16(b, p).toLong() and 0xffff) or ((u16(b, p + 2).toLong() and 0xffff) shl 16)
    private fun str(b: ByteArray, p: Int, n: Int) = String(b, p, n.coerceAtLeast(0), Charsets.ISO_8859_1).trim { it <= ' ' || it == '\u0000' }

    fun parse(b: ByteArray): DicomResult {
        var syntax = "1.2.840.10008.1.2.1"
        var p = if (isDicom(b)) 132 else 0
        // file meta group is always explicit little endian
        while (p + 8 <= b.size && u16(b, p) == 0x0002) {
            val el = u16(b, p + 2); val vr = String(b, p + 4, 2, Charsets.ISO_8859_1)
            val long = vr in LONG_VR
            val len = if (long) u32(b, p + 8).toInt() else u16(b, p + 6)
            val data = p + if (long) 12 else 8
            if (el == 0x0010) syntax = str(b, data, len)
            p = data + len
        }
        val implicit = syntax == "1.2.840.10008.1.2"
        when (syntax) {
            "1.2.840.10008.1.2", "1.2.840.10008.1.2.1", "1.2.840.10008.1.2.4.50", "1.2.840.10008.1.2.4.51" -> {}
            "1.2.840.10008.1.2.2" -> throw DicomUnsupported("big-endian DICOM is not supported")
            "1.2.840.10008.1.2.1.99" -> throw DicomUnsupported("deflated DICOM is not supported")
            "1.2.840.10008.1.2.5" -> throw DicomUnsupported("RLE-compressed DICOM is not supported")
            else -> throw DicomUnsupported("this DICOM compression ($syntax) is not supported; export it as PNG or JPEG")
        }
        val t = Tags()
        p = readDataset(b, p, implicit, t)
        if (t.pixelStart < 0) throw DicomUnsupported("no image in this DICOM file")
        val jpegSyntax = syntax.startsWith("1.2.840.10008.1.2.4.")
        val total = t.frames.coerceAtLeast(1)
        val step = if (total > 8) total / 8.0 else 1.0
        val wanted = (0 until minOf(total, 8)).map { (it * step).toInt() }
        val note = if (total > 8) "DICOM has $total frames; 8 evenly spaced frames were used" else null
        val frames = ArrayList<DicomFrame>()
        if (jpegSyntax) {
            val frags = fragments(b, t.pixelStart)
            wanted.forEach { i ->
                val data = if (frags.size == total) frags[i] else frags.reduce { a, c -> a + c }
                // fragments are padded to an even length
                val clean = if (data.size > 2 && data.last() == 0.toByte() && data[data.size - 2] == 0xD9.toByte()) data.copyOf(data.size - 1) else data
                frames += DicomFrame(t.cols, t.rows, null, 0, clean)
            }
        } else {
            val per = t.rows * t.cols * t.samples * (t.bitsAlloc / 8)
            wanted.forEach { i -> frames += render(b, t.pixelStart + i * per, t) }
        }
        return DicomResult(frames, note)
    }

    /** Reads elements until the pixel data; returns the position after the dataset (or where it stopped). */
    private fun readDataset(b: ByteArray, start: Int, implicit: Boolean, t: Tags): Int {
        var p = start
        while (p + 8 <= b.size) {
            val g = u16(b, p); val e = u16(b, p + 2)
            var vr = ""
            val len: Long; val data: Int
            if (implicit || g == 0xFFFE) { len = u32(b, p + 4); data = p + 8 }
            else {
                vr = String(b, p + 4, 2, Charsets.ISO_8859_1)
                if (vr in LONG_VR) { len = u32(b, p + 8); data = p + 12 } else { len = u16(b, p + 6).toLong(); data = p + 8 }
            }
            if (g == 0x7FE0 && e == 0x0010) { t.pixelStart = data; t.pixelLen = len; return data }
            if (len == 0xFFFFFFFFL) { p = skipUndefined(b, data, implicit); continue } // sequence of items
            val n = len.toInt()
            if (g == 0x0028) {
                when (e) {
                    0x0002 -> t.samples = u16(b, data)
                    0x0004 -> t.photo = str(b, data, n)
                    0x0006 -> t.planar = u16(b, data)
                    0x0008 -> t.frames = str(b, data, n).toIntOrNull() ?: 1
                    0x0010 -> t.rows = u16(b, data)
                    0x0011 -> t.cols = u16(b, data)
                    0x0100 -> t.bitsAlloc = u16(b, data)
                    0x0101 -> t.bitsStored = u16(b, data)
                    0x0103 -> t.pixelRep = u16(b, data)
                    0x1050 -> t.wc = str(b, data, n).split('\\').first().trim().toDoubleOrNull()
                    0x1051 -> t.ww = str(b, data, n).split('\\').first().trim().toDoubleOrNull()
                    0x1052 -> t.intercept = str(b, data, n).trim().toDoubleOrNull() ?: 0.0
                    0x1053 -> t.slope = str(b, data, n).trim().toDoubleOrNull() ?: 1.0
                }
            }
            p = data + n
        }
        return p
    }

    /** Skips items up to the sequence delimiter, including nested sequences. */
    private fun skipUndefined(b: ByteArray, start: Int, implicit: Boolean): Int {
        var p = start
        while (p + 8 <= b.size) {
            val g = u16(b, p); val e = u16(b, p + 2); val len = u32(b, p + 4)
            if (g == 0xFFFE && e == 0xE0DD) return p + 8
            if (g == 0xFFFE && e == 0xE000) {
                if (len == 0xFFFFFFFFL) { // item of unknown length: elements until the item delimiter
                    p += 8
                    while (p + 8 <= b.size && !(u16(b, p) == 0xFFFE && u16(b, p + 2) == 0xE00D)) {
                        val vr = if (implicit) "" else String(b, p + 4, 2, Charsets.ISO_8859_1)
                        val long = !implicit && vr in LONG_VR
                        val l = if (implicit || long) u32(b, p + (if (implicit) 4 else 8)) else u16(b, p + 6).toLong()
                        val d = p + if (implicit) 8 else if (long) 12 else 8
                        p = if (l == 0xFFFFFFFFL) skipUndefined(b, d, implicit) else d + l.toInt()
                    }
                    p += 8
                } else p += 8 + len.toInt()
            } else return p
        }
        return p
    }

    /** Encapsulated pixel data: the fragments after the offset table. */
    private fun fragments(b: ByteArray, start: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var p = start
        var first = true
        while (p + 8 <= b.size) {
            val g = u16(b, p); val e = u16(b, p + 2); val len = u32(b, p + 4).toInt()
            if (g == 0xFFFE && e == 0xE0DD) break
            if (g == 0xFFFE && e == 0xE000) { if (!first) out += b.copyOfRange(p + 8, minOf(b.size, p + 8 + len)); first = false }
            p += 8 + len
        }
        if (out.isEmpty()) throw DicomUnsupported("no image data in this DICOM file")
        return out
    }

    private fun render(b: ByteArray, at: Int, t: Tags): DicomFrame {
        val n = t.rows * t.cols
        require(t.rows > 0 && t.cols > 0 && n <= 100_000_000) { "bad image size" }
        if (t.bitsAlloc != 8 && t.bitsAlloc != 16) throw DicomUnsupported("${t.bitsAlloc}-bit pixel data is not supported")
        val bytes = t.bitsAlloc / 8
        if (at + n * t.samples * bytes > b.size) throw DicomUnsupported("the pixel data is truncated")
        if (t.samples == 3) {
            if (t.bitsAlloc != 8) throw DicomUnsupported("16-bit colour DICOM is not supported")
            val out = ByteArray(n * 3)
            for (i in 0 until n) for (c in 0..2) out[i * 3 + c] = if (t.planar == 1) b[at + c * n + i] else b[at + i * 3 + c]
            if (t.photo.startsWith("YBR")) for (i in 0 until n) {
                val y = out[i * 3].toInt() and 0xff; val cb = (out[i * 3 + 1].toInt() and 0xff) - 128; val cr = (out[i * 3 + 2].toInt() and 0xff) - 128
                out[i * 3] = (y + 1.402 * cr).toInt().coerceIn(0, 255).toByte()
                out[i * 3 + 1] = (y - 0.344136 * cb - 0.714136 * cr).toInt().coerceIn(0, 255).toByte()
                out[i * 3 + 2] = (y + 1.772 * cb).toInt().coerceIn(0, 255).toByte()
            }
            return DicomFrame(t.cols, t.rows, out, 3, null)
        }
        val v = DoubleArray(n) { i ->
            val raw = if (bytes == 1) b[at + i].toInt() and 0xff
            else u16(b, at + i * 2).let { x -> if (t.pixelRep == 1 && x > 0x7FFF) x - 0x10000 else x }
            raw * t.slope + t.intercept
        }
        // window from the file when it has one, otherwise the full range of the picture
        val lo: Double; val hi: Double
        if (t.wc != null && t.ww != null && t.ww!! > 1) { lo = t.wc!! - t.ww!! / 2; hi = t.wc!! + t.ww!! / 2 }
        else { lo = v.min(); hi = maxOf(v.max(), lo + 1) }
        val invert = t.photo == "MONOCHROME1"
        val out = ByteArray(n) { i ->
            val g = ((v[i] - lo) / (hi - lo) * 255).toInt().coerceIn(0, 255)
            (if (invert) 255 - g else g).toByte()
        }
        return DicomFrame(t.cols, t.rows, out, 1, null)
    }
}
