package com.clinora.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.DataInputStream
import java.io.InputStream

const val UNSUPPORTED = "Only MedGemma 1 4B (Gemma 3) with a 4-bit main model and an 8-bit mmproj is supported."
const val MIN_RAM_GB = 8

enum class Kind { MODEL, MMPROJ, OTHER }

/** problem == null means the file is usable. */
/** dim: the model's embedding size, or the mmproj's projection size; used to pair the two files. */
class Verdict(val kind: Kind, val problem: String?, val dim: Long? = null)

object ModelGate {
    // ggml tensor types: Q4_0, Q4_1, Q4_K, IQ4_NL, IQ4_XS are 4-bit; Q8_0 is 8-bit
    private val FOUR_BIT = setOf(2, 3, 12, 20, 23)
    private const val Q8_0 = 8

    /** Marketed RAM. Phones report less than the label (8 GB shows about 7.5), so round up. */
    fun ramGb(c: Context): Int {
        val m = ActivityManager.MemoryInfo()
        (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(m)
        val bytes = if (Build.VERSION.SDK_INT >= 34) m.advertisedMem else m.totalMem
        val gib = 1L shl 30
        return ((bytes + gib - 1) / gib).toInt()
    }

    /** Hard RAM block first, then the file itself decides whether it is the model or the mmproj. */
    fun check(input: InputStream, ramGb: Int): Verdict {
        val gguf = runCatching { read(DataInputStream(input.buffered(1 shl 16))) }.getOrNull()
            ?: return Verdict(Kind.OTHER, UNSUPPORTED)
        val arch = gguf.meta["general.architecture"]
        if (arch == "clip") {
            // vision encoder: most 2-D weights must be Q8_0
            val w = gguf.types.filter { it.dims >= 2 }.map { it.type }
            val ok = w.isNotEmpty() && w.count { it == Q8_0 } * 2 > w.size
            return Verdict(Kind.MMPROJ, if (ok) null else "The mmproj must be 8-bit (Q8_0).", gguf.meta["clip.vision.projection_dim"] as? Long)
        }
        if (gguf.meta["general.type"] == "adapter")
            return Verdict(Kind.OTHER, "This is a LoRA adapter. Merge it into the model and export one .gguf first.")
        val ffn = gguf.types.filter { it.name.endsWith("ffn_gate.weight") || it.name.endsWith("ffn_up.weight") }.map { it.type }
        if (arch == "gemma4") return Verdict(Kind.OTHER, "MedGemma 2 is not supported. Use MedGemma 1 4B (Gemma 3).")
        // every descriptive text field of the file (name, base model, source ...)
        val text = gguf.meta.filterKeys { it.startsWith("general.") }.values.filterIsInstance<String>().joinToString(" ").lowercase()
        if (Regex("medgemma[-_ ]*(v|version)?[-_ ]*1\\.5").containsMatchIn(text))
            return Verdict(Kind.OTHER, "MedGemma 1.5 is not supported. Use MedGemma 1 4B.")
        val ok = arch == "gemma3" && gguf.meta["gemma3.block_count"] == 34L && gguf.meta["gemma3.embedding_length"] == 2560L &&
            "medgemma" in text && ffn.isNotEmpty()
        if (!ok) return Verdict(Kind.OTHER, UNSUPPORTED)
        val dim = gguf.meta["gemma3.embedding_length"] as? Long
        if (ramGb < MIN_RAM_GB) return Verdict(Kind.MODEL, "This device has $ramGb GB RAM. Clinora needs at least $MIN_RAM_GB GB.", dim)
        if (ffn.count { it in FOUR_BIT } * 2 <= ffn.size) return Verdict(Kind.MODEL, "The main model must be 4-bit.", dim)
        return Verdict(Kind.MODEL, null, dim)
    }

    private class Tensor(val name: String, val dims: Int, val type: Int)
    private class Gguf(val meta: Map<String, Any>, val types: List<Tensor>)

    private fun DataInputStream.u32() = Integer.reverseBytes(readInt()).toLong() and 0xffffffffL
    private fun DataInputStream.u64() = java.lang.Long.reverseBytes(readLong())
    private fun DataInputStream.skipFully(n: Long) {
        require(n >= 0)
        var left = n
        while (left > 0) {
            val s = skip(left)
            if (s > 0) left -= s else { readByte(); left-- }
        }
    }
    private fun DataInputStream.str(): String {
        val n = u64()
        require(n in 0..65536)
        return ByteArray(n.toInt()).also { readFully(it) }.decodeToString()
    }
    private fun size(t: Long) = when (t) {
        0L, 1L, 7L -> 1L; 2L, 3L -> 2L; 4L, 5L, 6L -> 4L; 10L, 11L, 12L -> 8L
        else -> error("bad type")
    }

    private fun read(d: DataInputStream): Gguf {
        require(d.u32() == 0x46554747L) // "GGUF"
        require(d.u32() in 2L..3L)
        val tensors = d.u64()
        val count = d.u64()
        require(count in 1..10_000 && tensors in 1..100_000)
        val out = HashMap<String, Any>()
        repeat(count.toInt()) {
            val key = d.str()
            when (val t = d.u32()) {
                8L -> out[key] = d.str()
                4L -> out[key] = d.u32()
                9L -> {
                    val et = d.u32()
                    val n = d.u64()
                    require(n in 0..2_000_000)
                    if (et == 8L) repeat(n.toInt()) { d.skipFully(d.u64()) }
                    else d.skipFully(n * size(et))
                }
                else -> d.skipFully(size(t))
            }
        }
        val list = ArrayList<Tensor>()
        repeat(tensors.toInt()) {
            val name = d.str()
            val dims = d.u32().toInt()
            require(dims in 1..8)
            repeat(dims) { d.u64() }
            val type = d.u32().toInt()
            d.u64() // data offset
            list += Tensor(name, dims, type)
        }
        return Gguf(out, list)
    }
}
