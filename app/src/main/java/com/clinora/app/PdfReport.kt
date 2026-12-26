package com.clinora.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import java.io.OutputStream
import java.text.DateFormat
import java.util.Date

/** A4 report: question, images, answer. */
object PdfReport {
    private const val W = 595
    private const val H = 842
    private const val M = 40

    fun write(c: Context, t: Turn, out: OutputStream) {
        val doc = PdfDocument()
        var n = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, n).create())
        var y = M.toFloat()
        fun newPage() {
            doc.finishPage(page)
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, ++n).create())
            y = M.toFloat()
        }
        val paint = TextPaint().apply { textSize = 11f; isAntiAlias = true }
        fun text(s: String) {
            @Suppress("DEPRECATION")
            val l = StaticLayout(s, paint, W - 2 * M, android.text.Layout.Alignment.ALIGN_NORMAL, 1.2f, 0f, false)
            for (i in 0 until l.lineCount) {
                val top = l.getLineTop(i)
                val height = l.getLineBottom(i) - top
                if (y + height > H - M) newPage()
                page.canvas.save()
                page.canvas.translate(M.toFloat(), y - top)
                page.canvas.clipRect(0, top, W - 2 * M, top + height)
                l.draw(page.canvas)
                page.canvas.restore()
                y += height
            }
            y += 12
        }
        text("Clinora report, ${DateFormat.getDateTimeInstance().format(Date())}")
        text("Question:\n${t.question}")
        t.images.forEach { name ->
            val b = BitmapFactory.decodeFile(File(Attachments.dir(c), name).path) ?: return@forEach
            val k = minOf((W - 2f * M) / b.width, 300f / b.height)
            if (y + b.height * k > H - M) newPage()
            page.canvas.drawBitmap(b, null, RectF(M.toFloat(), y, M + b.width * k, y + b.height * k), null)
            y += b.height * k + 12
        }
        text("Answer:\n${t.answer}")
        text("AI-generated draft. A qualified clinician must verify it.")
        doc.finishPage(page)
        doc.writeTo(out)
        doc.close()
    }
}
