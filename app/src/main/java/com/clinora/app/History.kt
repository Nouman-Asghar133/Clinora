package com.clinora.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Turn(val question: String, val answer: String, val images: List<String>)

/** One JSON file per conversation in app-private storage. */
object History {
    private fun dir(c: Context) = File(c.filesDir, "chats").apply { mkdirs() }
    private fun file(c: Context, id: String) = File(dir(c), "$id.json")

    /** Newest first: id to title. Also imports the old single history. */
    private fun titleFile(c: Context, id: String) = File(dir(c), "$id.title")
    fun rename(c: Context, id: String, title: String) = titleFile(c, id).writeText(title.trim().take(60))

    fun list(c: Context): List<Pair<String, String>> {
        val old = File(c.filesDir, "history.json")
        if (old.exists()) old.renameTo(file(c, "1"))
        return dir(c).listFiles().orEmpty().filter { it.extension == "json" }.sortedByDescending { it.lastModified() }.map {
            val id = it.nameWithoutExtension
            id to (titleFile(c, id).takeIf { it.exists() }?.readText()?.ifBlank { null }
                ?: load(c, id).firstOrNull()?.question?.take(40) ?: "New chat")
        }
    }

    fun load(c: Context, id: String): List<Turn> = runCatching {
        val a = JSONArray(file(c, id).readText())
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            val im = o.getJSONArray("i")
            Turn(o.getString("q"), o.getString("a"), List(im.length()) { im.getString(it) })
        }
    }.getOrDefault(emptyList())

    fun save(c: Context, id: String, turns: List<Turn>) = file(c, id).writeText(JSONArray(turns.map {
        JSONObject().put("q", it.question).put("a", it.answer).put("i", JSONArray(it.images))
    }).toString())

    fun delete(c: Context, id: String) {
        load(c, id).flatMap { it.images }.forEach { File(Attachments.dir(c), it).delete() }
        file(c, id).delete()
        titleFile(c, id).delete()
    }

    private fun clean(s: String) =
        s.replace(Regex("<\\|[^>\\s]{1,20}>|<[^<>\\s|]{1,20}\\|>|<(start_of_turn|end_of_turn|start_of_image|end_of_image|__media__)>|\u0001"), "")

    fun prompt(past: List<Turn>, question: String, docs: String, images: Int, radiologyRule: Boolean): String {
        // Gemma 3 turns (MedGemma 1)
        fun user(s: String) = "<start_of_turn>user\n$s<end_of_turn>\n<start_of_turn>model\n"
        val old = past.takeLast(2).joinToString("") {
            "<start_of_turn>user\n${clean(it.question).take(1000)}<end_of_turn>\n<start_of_turn>model\n${clean(it.answer).take(1500)}<end_of_turn>\n"
        }
        val rule = if (!radiologyRule) "" else
            "\nWrite a radiology report with exactly these headings: Findings: and Impression:.\n"
        val doc = if (docs.isEmpty()) "" else "Attached material:\n${clean(docs)}\n\n"
        return old + user("\u0001".repeat(images) + rule + doc + clean(question))
    }
}
