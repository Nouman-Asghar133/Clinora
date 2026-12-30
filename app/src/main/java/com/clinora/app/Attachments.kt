package com.clinora.app

import android.content.Context
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

/** images = file names of JPEG copies in filesDir/images */
class Attachment(val name: String, val text: String = "", val images: List<String> = emptyList(), val note: String? = null)

/** The PDF needs a password; the screen asks for it and calls read() again. */
class PasswordRequired(val wrong: Boolean) : Exception("This PDF is password-protected")

object Attachments {
    private const val MAX_SIDE = 1536
    fun dir(c: Context) = File(c.filesDir, "images").apply { mkdirs() }

    fun name(c: Context, uri: Uri): String =
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    private fun open(c: Context, uri: Uri) = c.contentResolver.openInputStream(uri) ?: error("Cannot open the file")

    private fun head(c: Context, uri: Uri): ByteArray = open(c, uri).use { i ->
        val b = ByteArray(140); var n = 0
        while (n < b.size) { val k = i.read(b, n, b.size - n); if (k < 0) break; n += k }
        b.copyOf(n)
    }

    private fun starts(h: ByteArray, s: String) = h.size >= s.length && String(h, 0, s.length, Charsets.ISO_8859_1) == s

    /** The file's content decides what it is, not its extension (phones often name files wrongly). */
    private fun kind(h: ByteArray, ext: String): String = when {
        Dicom.isDicom(h) -> "dicom"
        starts(h, "%PDF") -> "pdf"
        starts(h, "II*") || starts(h, "MM\u0000*") || starts(h, "II+") -> "tiff"
        starts(h, "PK") -> "docx"
        ext == "pdf" -> "pdf"
        ext == "docx" -> "docx"
        ext in setOf("dcm", "dicom") -> "dicom"
        ext in setOf("tif", "tiff") -> "tiff"
        ext in setOf("txt", "csv", "tsv", "md", "json", "xml", "log", "text") -> "text"
        else -> "image"
    }

    fun read(c: Context, uri: Uri, password: String? = null): Attachment {
        val name = name(c, uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (kind(head(c, uri), ext)) {
            "text" -> Attachment(name, open(c, uri).bufferedReader().use { it.readText() })
            "docx" -> docx(c, uri, name)
            "pdf" -> pdf(c, uri, name, password)
            "dicom" -> dicom(c, uri, name)
            "tiff" -> Attachment(name, images = tiff(c, uri, ext))
            else -> Attachment(name, images = listOf(save(c, image(c, uri, ext))))
        }
    }

    // ---------- DOCX: text and embedded pictures
    private fun docx(c: Context, uri: Uri, name: String): Attachment {
        val text = StringBuilder()
        val pictures = ArrayList<String>()
        ZipInputStream(open(c, uri)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val n = e.name.lowercase()
                if (n == "word/document.xml") {
                    val out = StringBuilder(); val buf = CharArray(65536); val r = zip.bufferedReader()
                    while (true) {
                        val k = r.read(buf); if (k < 0) break
                        out.append(buf, 0, k)
                        require(out.length < 60_000_000) { "Document is unsafely large" } // zip-bomb guard
                    }
                    text.append(out.toString().replace("</w:p>", "\n").replace("<w:tab/>", "\t").replace(Regex("<[^>]*>"), "")
                        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&"))
                } else if (n.startsWith("word/media/") && n.substringAfterLast('.') in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp")) {
                    val bytes = zip.readBytes()
                    require(bytes.size < 60_000_000) { "Picture is unsafely large" }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { pictures += save(c, it) }
                }
            }
        }
        require(text.isNotEmpty() || pictures.isNotEmpty()) { "This is not a Word document" }
        return Attachment(name, text.toString(), pictures)
    }

    // ---------- PDF: text pages as text, pages with pictures (and scans) as images
    private fun pdf(c: Context, uri: Uri, name: String, password: String?): Attachment {
        PDFBoxResourceLoader.init(c.applicationContext)
        val doc = try { open(c, uri).use { PDDocument.load(it, password ?: "") } }
        catch (e: InvalidPasswordException) { throw PasswordRequired(wrong = password != null) }
        doc.use {
            val text = StringBuilder()
            val toRender = ArrayList<Int>()
            val stripper = PDFTextStripper()
            for (i in 0 until it.numberOfPages) {
                stripper.startPage = i + 1; stripper.endPage = i + 1
                val t = runCatching { stripper.getText(it).trim() }.getOrDefault("")
                if (t.isNotEmpty()) text.append("[Page ${i + 1}]\n").append(t).append("\n\n")
                val res = it.getPage(i).resources
                val hasPicture = res != null && res.xObjectNames.any { n -> runCatching { res.getXObject(n) is PDImageXObject }.getOrDefault(false) }
                if (hasPicture || t.length < 20) toRender += i // scans, PACS exports, mixed pages
            }
            val images = renderPages(c, uri, it, toRender)
            return Attachment(name, text.toString(), images)
        }
    }

    private fun renderPages(c: Context, uri: Uri, doc: PDDocument, pages: List<Int>): List<String> {
        if (pages.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        // encrypted files were opened by PDFBox, so PDFBox draws them; the rest use Android's fast renderer
        var native: PdfRenderer? = null
        var fd: android.os.ParcelFileDescriptor? = null
        if (!doc.isEncrypted) runCatching { fd = c.contentResolver.openFileDescriptor(uri, "r"); native = PdfRenderer(fd!!) }
        try {
            for (i in pages) {
                val bmp = runCatching { native?.let { r -> r.openPage(i).use { p -> drawNative(p) } } }.getOrNull() ?: run {
                    val box = doc.getPage(i).mediaBox
                    PDFRenderer(doc).renderImage(i, MAX_SIDE / maxOf(box.width, box.height))
                }
                out += save(c, bmp)
            }
        } finally { native?.close(); fd?.close() }
        return out
    }

    private fun drawNative(p: PdfRenderer.Page): Bitmap {
        val k = MAX_SIDE.toFloat() / maxOf(p.width, p.height)
        val b = Bitmap.createBitmap(maxOf(1, (p.width * k).toInt()), maxOf(1, (p.height * k).toInt()), Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.WHITE)
        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return b
    }

    // ---------- DICOM
    private fun dicom(c: Context, uri: Uri, name: String): Attachment {
        val r = try { Dicom.parse(open(c, uri).use { it.readBytes() }) } catch (e: DicomUnsupported) { throw IllegalArgumentException(e.message) }
        val saved = r.frames.map { f ->
            if (f.jpeg != null) save(c, BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size) ?: error("Could not decode the JPEG inside the DICOM file"))
            else {
                val px = f.pixels!!; val n = f.w * f.h
                val argb = IntArray(n) { i ->
                    if (f.channels == 1) { val g = px[i].toInt() and 0xff; Color.rgb(g, g, g) }
                    else Color.rgb(px[i * 3].toInt() and 0xff, px[i * 3 + 1].toInt() and 0xff, px[i * 3 + 2].toInt() and 0xff)
                }
                save(c, Bitmap.createBitmap(argb, f.w, f.h, Bitmap.Config.ARGB_8888))
            }
        }
        return Attachment(name, images = saved, note = r.note)
    }

    // ---------- pictures
    private fun image(c: Context, uri: Uri, ext: String): Bitmap {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val k = minOf(1f, MAX_SIDE.toFloat() / maxOf(info.size.width, info.size.height))
                    d.setTargetSize(maxOf(1, (info.size.width * k).toInt()), maxOf(1, (info.size.height * k).toInt()))
                }
            }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open(c, uri).use { BitmapFactory.decodeStream(it, null, o) }
            o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / MAX_SIDE)
            o.inJustDecodeBounds = false
            val b = open(c, uri).use { BitmapFactory.decodeStream(it, null, o) } ?: error("unreadable")
            val deg = open(c, uri).use { ExifInterface(it).rotationDegrees }
            return if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        } catch (e: Exception) {
            val why = when {
                ext in setOf("heic", "heif") && Build.VERSION.SDK_INT < 28 -> "HEIC needs Android 9 or newer. Export the picture as JPEG."
                ext == "avif" && Build.VERSION.SDK_INT < 31 -> "AVIF needs Android 12 or newer. Export the picture as JPEG."
                else -> "This picture format could not be read (${e.message ?: "unknown"}). Export it as JPEG or PNG."
            }
            throw IllegalArgumentException(why)
        }
    }

    /** Every page. Grey or RGB, 8 or 16 bit, scaled to the image's own min and max. */
    private fun tiff(c: Context, uri: Uri, ext: String): List<String> = try {
        open(c, uri).use { mil.nga.tiff.TiffReader.readTiff(it) }.fileDirectories.map { save(c, tiffPage(it)) }
    } catch (e: Exception) {
        // some TIFFs use compression the reader lacks: let Android try, then explain
        val b = runCatching { open(c, uri).use { BitmapFactory.decodeStream(it) } }.getOrNull()
            ?: throw IllegalArgumentException("This TIFF uses a compression that cannot be read here. Export it as PNG or JPEG.")
        listOf(save(c, b))
    }

    private fun tiffPage(dir: mil.nga.tiff.FileDirectory): Bitmap {
        val w = dir.imageWidth.toInt()
        val h = dir.imageHeight.toInt()
        require(w.toLong() * h <= 40_000_000) { "TIFF is too large" }
        val ras = dir.readRasters()
        val bands = if (dir.samplesPerPixel >= 3) 3 else 1
        val step = maxOf(1, maxOf(w, h) / MAX_SIDE)
        val ow = w / step
        val oh = h / step
        val v = FloatArray(ow * oh * bands) { i ->
            ras.getPixelSample(i % bands, (i / bands % ow) * step, (i / bands / ow) * step).toFloat()
        }
        val lo = v.minOrNull()!!
        val range = maxOf(1f, v.maxOrNull()!! - lo)
        val invert = dir.photometricInterpretation == 0
        val px = IntArray(ow * oh) { p ->
            fun at(b: Int) = ((v[p * bands + minOf(b, bands - 1)] - lo) * 255 / range).toInt().let { if (invert) 255 - it else it }
            Color.rgb(at(0), at(1), at(2))
        }
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    private fun save(c: Context, b: Bitmap): String {
        val name = "${UUID.randomUUID()}.jpg"
        // white background so transparent PNGs do not turn black; large pictures are scaled down
        val k = minOf(1f, MAX_SIDE.toFloat() / maxOf(b.width, b.height))
        val w = maxOf(1, (b.width * k).toInt()); val h = maxOf(1, (b.height * k).toInt())
        val flat = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(b, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG)) }
        File(dir(c), name).outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        flat.recycle()
        return name
    }

    fun rgb(c: Context, name: String): Img {
        val b = BitmapFactory.decodeFile(File(dir(c), name).path)
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val out = ByteArray(px.size * 3) { i -> (px[i / 3] shr (16 - 8 * (i % 3))).toByte() }
        val img = Img(out, b.width, b.height)
        b.recycle()
        return img
    }
}
