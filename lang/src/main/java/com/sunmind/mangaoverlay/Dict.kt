package com.sunmind.mangaoverlay

import android.content.Context
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** พจนานุกรมอังกฤษ->ไทย (Thai WordNet + Princeton WordNet) ใช้ออฟไลน์ */
object Dict {
    private var map: HashMap<String, String>? = null
    private val irregular = mapOf(
        "was" to "be", "were" to "be", "am" to "be", "is" to "be", "are" to "be", "been" to "be",
        "had" to "have", "has" to "have", "did" to "do", "does" to "do", "done" to "do", "went" to "go", "gone" to "go",
        "said" to "say", "made" to "make", "took" to "take", "taken" to "take", "came" to "come", "saw" to "see", "seen" to "see",
        "knew" to "know", "known" to "know", "got" to "get", "gotten" to "get", "gave" to "give", "given" to "give",
        "found" to "find", "thought" to "think", "told" to "tell", "became" to "become", "left" to "leave", "felt" to "feel",
        "brought" to "bring", "began" to "begin", "begun" to "begin", "kept" to "keep", "held" to "hold", "wrote" to "write",
        "written" to "write", "stood" to "stand", "heard" to "hear", "meant" to "mean", "met" to "meet", "ran" to "run",
        "paid" to "pay", "sat" to "sit", "spoke" to "speak", "spoken" to "speak", "led" to "lead", "grew" to "grow",
        "grown" to "grow", "lost" to "lose", "fell" to "fall", "fallen" to "fall", "sent" to "send", "built" to "build",
        "understood" to "understand", "drew" to "draw", "drawn" to "draw", "broke" to "break", "broken" to "break",
        "spent" to "spend", "won" to "win", "chose" to "choose", "chosen" to "choose", "ate" to "eat", "eaten" to "eat",
        "men" to "man", "women" to "woman", "children" to "child", "people" to "person", "feet" to "foot", "teeth" to "tooth")

    @Synchronized fun load(ctx: Context) {
        if (map != null) return
        val m = HashMap<String, String>(150000)
        ctx.assets.open("dict_en_th.tsv").bufferedReader().useLines { ls ->
            ls.forEach { l -> val i = l.indexOf('\t'); if (i > 0) m[l.substring(0, i)] = l.substring(i + 1) }
        }
        map = m
    }

    fun ready() = map != null

    /** คืนคำแปลทั้งหมดของคำเดียว (คั่นด้วย ;) รวมการแปลงรูปคำ -s -ed -ing */
    fun lookup(word: String): String? {
        val m = map ?: return null
        val k = word.lowercase()
        m[k]?.takeIf { it.isNotBlank() }?.let { return it }
        irregular[k]?.let { b -> m[b]?.takeIf { it.isNotBlank() }?.let { return it } }
        val c = ArrayList<String>()
        if (k.endsWith("ies")) c.add(k.dropLast(3) + "y")
        if (k.endsWith("ied")) c.add(k.dropLast(3) + "y")
        if (k.endsWith("es")) c.add(k.dropLast(2))
        if (k.endsWith("s")) c.add(k.dropLast(1))
        if (k.endsWith("ed")) { c.add(k.dropLast(2)); c.add(k.dropLast(1)); if (k.length > 4 && k[k.length - 3] == k[k.length - 4]) c.add(k.dropLast(3)) }
        if (k.endsWith("ing")) { val b = k.dropLast(3); c.add(b); c.add(b + "e"); if (b.length > 2 && b.last() == b[b.length - 2]) c.add(b.dropLast(1)) }
        if (k.endsWith("ly")) c.add(k.dropLast(2))
        for (x in c) m[x]?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /** แปลทีละคำ/วลี (จับคู่วลีสูงสุด 3 คำ) ใช้เมื่อเน็ตใช้ไม่ได้ */
    fun translate(s: String): String {
        val m = map ?: return ""
        val words = Regex("[A-Za-z]+(?:'[A-Za-z]+)?").findAll(s).map { it.value }.toList()
        val out = ArrayList<String>(); var hit = 0; var i = 0
        while (i < words.size) {
            var done = false
            for (n in 3 downTo 2) {
                if (i + n <= words.size) {
                    val g = m[words.subList(i, i + n).joinToString("_") { it.lowercase() }]
                    if (g != null) { out.add(g.substringBefore(';')); hit += n; i += n; done = true; break }
                }
            }
            if (done) continue
            val g = lookup(words[i])
            if (g != null) { hit++; g.substringBefore(';').let { if (it.isNotEmpty()) out.add(it) } } else out.add(words[i])
            i++
        }
        if (hit == 0) return ""
        val t = s.trimEnd()
        return out.joinToString(" ") + (if (t.endsWith("?")) "?" else if (t.endsWith("!")) "!" else "")
    }
}
