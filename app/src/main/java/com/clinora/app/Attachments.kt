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
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream

/** images = file names of JPEG copies in filesDir/images */
class Attachment(val name: String, val text: String = "", val images: List<String> = emptyList(), val note: String? = null)

object Attachments {
    fun dir(c: Context) = File(c.filesDir, "images").apply { mkdirs() }

    fun name(c: Context, uri: Uri): String =
        c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "file"

    fun read(c: Context, uri: Uri): Attachment {
        val name = name(c, uri)
        val ext = name.substringAfterLast('.', "").lowercase()
        fun open() = c.contentResolver.openInputStream(uri)!!
        return when (ext) {
            "txt", "csv" -> text(name, open().bufferedReader().use { it.readText() })
            "docx" -> text(name, docx(open()))
            "pdf" -> pdf(c, uri, name)
            "tif", "tiff" -> Attachment(name, images = tiff(c, open()))
            else -> Attachment(name, images = listOf(save(c, image(c, uri))))
        }
    }

    private fun text(name: String, s: String) = Attachment(name, s)

    private fun docx(input: java.io.InputStream): String = ZipInputStream(input).use { zip ->
        generateSequence { zip.nextEntry }.first { it.name == "word/document.xml" }
        // safety stop against zip bombs, far above any real document
        val out = StringBuilder()
        val buf = CharArray(65536)
        val r = zip.bufferedReader()
        while (true) {
            val k = r.read(buf)
            if (k < 0) break
            out.append(buf, 0, k)
            require(out.length < 30_000_000) { "Document is unsafely large" }
        }
        out.toString().replace("</w:p>", "\n").replace("<w:tab/>", "\t").replace(Regex("<[^>]*>"), "")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    }

    /** Text PDFs are read as text; scanned PDFs are sent as page images. */
    private fun pdf(c: Context, uri: Uri, name: String): Attachment {
        PDFBoxResourceLoader.init(c.applicationContext)
        val s = c.contentResolver.openInputStream(uri)!!.use { input ->
            PDDocument.load(input).use { PDFTextStripper().getText(it) }
        }
        if (s.isNotBlank()) return text(name, s)
        return c.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
            PdfRenderer(fd).use { r ->
                val pages = (0 until r.pageCount).map { i ->
                    r.openPage(i).use { p ->
                        val k = 1536f / maxOf(p.width, p.height)
                        val b = Bitmap.createBitmap((p.width * k).toInt(), (p.height * k).toInt(), Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        save(c, b)
                    }
                }
                Attachment(name, images = pages)
            }
        }
    }

    private fun image(c: Context, uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val k = minOf(1f, 1536f / maxOf(info.size.width, info.size.height))
                d.setTargetSize(maxOf(1, (info.size.width * k).toInt()), maxOf(1, (info.size.height * k).toInt()))
            }
        }
        fun open() = c.contentResolver.openInputStream(uri)!!
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, o) }
        o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / 1536)
        o.inJustDecodeBounds = false
        val b = open().use { BitmapFactory.decodeStream(it, null, o) } ?: error("This image format needs a newer Android version")
        val deg = open().use { ExifInterface(it).rotationDegrees }
        return if (deg == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
    }

    /** Every page. Grey or RGB, 8 or 16 bit, scaled to the image's own min and max. */
    private fun tiff(c: Context, input: java.io.InputStream): List<String> =
        input.use { mil.nga.tiff.TiffReader.readTiff(it) }.fileDirectories.map { save(c, tiffPage(it)) }

    private fun tiffPage(dir: mil.nga.tiff.FileDirectory): Bitmap {
        val w = dir.imageWidth.toInt()
        val h = dir.imageHeight.toInt()
        require(w.toLong() * h <= 40_000_000) { "TIFF is too large" }
        val ras = dir.readRasters()
        val bands = if (dir.samplesPerPixel >= 3) 3 else 1
        val step = maxOf(1, maxOf(w, h) / 1536)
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
        // white background so transparent PNGs do not turn black
        val flat = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(b, 0f, 0f, null) }
        File(dir(c), name).outputStream().use { flat.compress(Bitmap.CompressFormat.JPEG, 92, it) }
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
