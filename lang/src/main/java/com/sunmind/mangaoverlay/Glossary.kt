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

/** ศัพท์เฉพาะที่ผู้ใช้กำหนด + คำลงท้ายญี่ปุ่น ให้คำแปลอ่านลื่นแบบมังงะ */
object Glossary {
    private fun word(a: String) = Regex("(?i)(?<![A-Za-z])" + Regex.escape(a) + "(?![A-Za-z])")
    private val terms = listOf(
        "onii-chan" to "โอนี่จัง", "oniichan" to "โอนี่จัง", "onee-chan" to "โอเนะจัง", "oneechan" to "โอเนะจัง",
        "onii-san" to "โอนี่ซัง", "onee-san" to "โอเนะซัง", "senpai" to "เซมไป", "sensei" to "เซนเซ", "kouhai" to "โคไฮ"
    ).map { (a, b) -> word(a) to b }
    private val suffixes = listOf("san" to "ซัง", "kun" to "คุง", "chan" to "จัง", "sama" to "ซามะ", "dono" to "โดโนะ", "sensei" to "เซนเซ", "senpai" to "เซมไป")
        .map { (a, b) -> Regex("(?i)(?<=[A-Za-z])-" + a + "(?![A-Za-z])") to " $b" }
    // ต้องเป็นคำลงท้ายจริง (ตามด้วยช่องว่าง/วรรคตอน/จบข้อความ) ไม่งั้น "จังหวะ" ฯลฯ จะถูกต่อติดคำหน้า
    private val joinRe = Regex("\\s+(ซัง|คุง|จัง|ซามะ|โดโนะ|เซนเซ|เซมไป)(?=\\s|$|[!?…,.\"'”)])")

    @Volatile private var userKey: String? = null
    @Volatile private var userRules: List<Pair<Regex, String>> = emptyList()

    private fun user(): List<Pair<Regex, String>> {
        val g = Prefs.glossary
        if (g != userKey) {
            userRules = g.lines().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0) return@mapNotNull null
                val k = line.substring(0, i).trim(); val v = line.substring(i + 1).trim()
                if (k.isEmpty() || v.isEmpty()) null else word(k) to v
            }.sortedByDescending { it.first.pattern.length }
            userKey = g
        }
        return userRules
    }

    fun pre(s: String): String {
        var t = s
        for ((r, b) in terms) t = r.replace(t, Regex.escapeReplacement(b))
        for ((r, b) in suffixes) t = r.replace(t, Regex.escapeReplacement(b))
        for ((r, v) in user()) t = r.replace(t, Regex.escapeReplacement(v))
        return t
    }

    fun post(s: String): String {
        var t = s.replace(joinRe, "$1").replace(Regex("\\s+([!?…])"), "$1")
        if (t.endsWith(".") && !t.endsWith("..")) t = t.dropLast(1)
        return t
    }
}
