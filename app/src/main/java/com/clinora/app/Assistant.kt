package com.clinora.app

import android.content.Context
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/** Handles any number of images and any length of text by working in parts that fit the model. */
object Assistant {
    private const val PART = 5000 // characters per pass
    private const val BATCH = 4   // images per pass

    private fun run(c: Context, prompt: String, images: List<String>, onText: ((String) -> Unit)? = null): String {
        val px = images.map { Attachments.rgb(c, it) }
        return Engine.generate(prompt.encodeToByteArray(), px.map { it.rgb }.toTypedArray(),
            px.map { it.w }.toIntArray(), px.map { it.h }.toIntArray(),
            onText?.let { f -> TokenListener { f(it.decodeToString()) } }).decodeToString()
    }

    suspend fun answer(c: Context, past: List<Turn>, q: String, docs: String, images: List<String>,
                       live: (String) -> Unit, progress: (String) -> Unit): String {
        suspend fun step(label: String, text: String, im: List<String> = emptyList()): String {
            coroutineContext.ensureActive() // Stop button takes effect between passes
            progress(label)
            return run(c, History.prompt(emptyList(), text, "", im.size, false), im)
                .ifEmpty { error("A part could not be processed") }
        }
        var material = docs
        var direct = images
        var condensed = false
        if (images.size > BATCH) {
            val batches = images.chunked(BATCH)
            material += batches.mapIndexed { i, b ->
                "Images ${i * BATCH + 1}-${i * BATCH + b.size}: " +
                    step("Images, part ${i + 1} of ${batches.size}", "Describe each image and every abnormality. Question: $q", b)
            }.joinToString("\n", prefix = "\n")
            direct = emptyList()
            condensed = true
        }
        var rounds = 0
        while (material.length > PART && rounds++ < 4) {
            val parts = material.chunked(PART)
            material = parts.mapIndexed { i, p ->
                step("Reading part ${i + 1} of ${parts.size}",
                    "Briefly note all facts, values and findings relevant to: ${q.take(500)}\n\n$p")
            }.joinToString("\n")
            condensed = true
        }
        check(material.length <= PART) { "The material is too long to condense" }
        // decide first, then force the report structure
        val radiology = images.chunked(BATCH).any {
            step("Checking image type", "Is any of these images a radiology study (X-ray, CT, MRI, ultrasound, " +
                "mammogram)? Answer only YES or NO.", it).trim().startsWith("yes", ignoreCase = true)
        }
        val prefix = if (radiology) "Findings:\n" else ""
        progress(if (direct.isNotEmpty()) "Analyzing images" else "Writing answer")
        fun final(history: List<Turn>) =
            run(c, History.prompt(history, q, material, direct.size, radiology) + prefix, direct) { live(prefix + it) }
        var out = final(past).ifEmpty { final(emptyList()) }
        if (radiology && out.isNotEmpty()) {
            out = prefix + out
            if (!out.contains("Impression", ignoreCase = true))
                out += "\n\nImpression:\n" + step("Writing impression", "Write only a short impression for:\n" + out.takeLast(PART))
        }
        Engine.releaseVision() // free the vision encoder as soon as the images are done
        return if (out.isEmpty() || !condensed) out
        else "$out\n\nNote: the input was long, so it was condensed in parts. Details may be missing; check the originals."
    }
}
