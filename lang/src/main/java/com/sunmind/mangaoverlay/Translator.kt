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

/**
 * ลำดับการแปล (เร็ว ไม่มี AI ไม่มีโมเดลในเครื่อง):
 * ตารางวลีมังงะ -> แคช -> Google (ทั้งชุด) -> Bing/Edge -> Google ทีละบรรทัด -> พจนานุกรม
 * ทุกชั้นมีตัวสำรอง จึงพยายามให้ทุกกรอบมีคำแปลเสมอ
 */
object Translator {
    private const val CACHE_VER = 5   // เปลี่ยนเมื่อสำนวน/วิธีแปลเปลี่ยน เพื่อทิ้งแคชเก่าที่คุณภาพต่ำ
    private lateinit var app: Context
    @Volatile var onStatus: ((String) -> Unit)? = null
    private val cache = LruCache<String, String>(5000)
    @Volatile private var lastErr = ""
    @Volatile private var lastEngine = ""
    @Volatile private var googleFails = 0
    @Volatile private var googleDownUntil = 0L
    @Volatile private var edgeFails = 0
    @Volatile private var edgeDownUntil = 0L
    @Volatile private var edgeTok: String? = null
    @Volatile private var edgeExp = 0L
    @Volatile private var glKey: String? = null
    @Volatile private var lastSave = 0L

    fun init(ctx: Context) {
        app = ctx.applicationContext
        val g = Prefs.glossary + "|" + Prefs.mangaStyle
        if (g != glKey) { cache.evictAll(); glKey = g; loadDisk(g) }
    }

    private fun sig(g: String) = "#" + (g.hashCode() * 31 + CACHE_VER)

    private fun loadDisk(g: String) {
        try {
            val f = File(app.filesDir, "tr_cache.tsv")
            if (!f.exists()) return
            val lines = f.readLines()
            if (lines.firstOrNull() != sig(g)) return
            for (k in 1 until lines.size) {
                val l = lines[k]
                val i = l.indexOf('\t')
                if (i > 0) cache.put(l.substring(0, i), l.substring(i + 1))
            }
        } catch (e: Exception) { }
    }

    @Synchronized private fun saveDisk() {
        try {
            val k0 = glKey ?: return
            val e = cache.snapshot().entries.toList().takeLast(2000)
            val sb = StringBuilder(sig(k0)).append('\n')
            for ((k, v) in e) if ('\t' !in k && '\n' !in k && '\t' !in v && '\n' !in v) {
                sb.append(k).append('\t').append(v).append('\n')
            }
            val tmp = File(app.filesDir, "tr_cache.tmp"); tmp.writeText(sb.toString())
            tmp.renameTo(File(app.filesDir, "tr_cache.tsv"))
        } catch (e: Exception) { }
    }

    /** บันทึกแคชแล้วปล่อยทุกอย่าง (init ครั้งถัดไปสร้างใหม่เอง) */
    @Synchronized fun close() {
        onStatus = null
        saveDisk()
    }

    private fun status(m: String) { onStatus?.invoke(m) }
    private fun setEngine(e: String) { if (e != lastEngine) { lastEngine = e; status("แปลด้วย: $e") } }
    fun engine() = lastEngine

    suspend fun warmUp() = coroutineScope {
        launch(Dispatchers.IO) { Dict.load(app) }
        launch(Dispatchers.IO) { callRetry("hi") }
        launch(Dispatchers.IO) { edgeToken(false) }
    }

    /** แปลเร็ว strict = ไม่ใช้พจนานุกรมแปลทีละคำกับประโยคยาว force = ลองตัวแปลที่เคยพักไว้ใหม่ */
    suspend fun translate(src: List<String>, strict: Boolean = true, force: Boolean = false): List<String?> = withContext(Dispatchers.IO) {
        val res = HashMap<String, String>()
        val miss = ArrayList<String>()
        if (force) { googleDownUntil = 0; edgeDownUntil = 0; googleFails = 0; edgeFails = 0 }
        for (s in src.distinct()) {
            val ph = if (Prefs.mangaStyle) Manga.phrase(s) else null
            if (ph != null) { res[s] = ph; continue }
            val c = cache.get(s)
            if (c != null) res[s] = c else miss.add(s)
        }
        if (miss.isNotEmpty()) coroutineScope {
            miss.chunked(12).map { ch -> async { runChain(ch, strict) } }.awaitAll().forEach { res.putAll(it) }
        }
        src.map { res[it]?.takeIf { t -> t.isNotBlank() } }
    }

    private suspend fun runChain(chunk: List<String>, strict: Boolean): Map<String, String> {
        val got = HashMap<String, String>()
        var rest = chunk
        fun take(m: Map<String, String>, engine: String) {
            if (m.isEmpty()) return
            for ((k, v) in m) { val t = Manga.style(k, Glossary.post(v)); if (t.isNotBlank()) { got[k] = t; cache.put(k, t) } }
            setEngine(engine)
            rest = rest.filter { it !in got }
        }
        val now = System.currentTimeMillis()
        // 1) Google (ส่งเป็นชุดเดียว จับคู่ทีละบรรทัดจาก segment ที่ Google ส่งกลับ)
        if (now >= googleDownUntil) {
            val g = google(rest)
            if (g.isNotEmpty()) { googleFails = 0; take(g, "Google") }
            else { if (++googleFails >= 2) googleDownUntil = now + 30000; status("Google แปลไม่ได้ ($lastErr)") }
        }
        // 2) Bing/Edge (ส่งเป็น array จับคู่ตามลำดับ)
        if (rest.isNotEmpty() && System.currentTimeMillis() >= edgeDownUntil) {
            val e = edge(rest)
            if (e.isNotEmpty()) { edgeFails = 0; take(e, "Bing") }
            else if (++edgeFails >= 2) edgeDownUntil = System.currentTimeMillis() + 30000
        }
        // 3) Google ทีละบรรทัด (ช้าลงนิดหน่อยแต่ครบ)
        if (rest.isNotEmpty() && System.currentTimeMillis() >= googleDownUntil) take(googleEach(rest), "Google")
        // 4) พจนานุกรม (ศัพท์สั้น ๆ เท่านั้น)
        if (rest.isNotEmpty()) {
            if (!Dict.ready()) Dict.load(app)
            val d = rest.filter { !strict || it.split(' ').count { w -> w.isNotBlank() } <= 4 }
                .associateWith { Dict.translate(it) }.filterValues { it.isNotBlank() }
            for ((k, v) in d) got[k] = v   // ไม่ใส่แคช: ครั้งหน้าลองตัวแปลที่ดีกว่าใหม่
            if (d.isNotEmpty()) setEngine("พจนานุกรม")
        }
        val t = System.currentTimeMillis()
        if (got.isNotEmpty() && t - lastSave > 20000) { lastSave = t; saveDisk() }
        return got
    }

    // ---------------- Google ----------------
    private fun google(chunk: List<String>): Map<String, String> {
        if (chunk.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        val pre = chunk.map { Glossary.pre(it) }
        val arr = call(pre.joinToString("\n")) ?: return out
        val joined = lines(arr)
        if (joined.size == chunk.size) chunk.indices.forEach { if (joined[it].isNotBlank()) out[chunk[it]] = joined[it] }
        return out
    }

    private suspend fun googleEach(chunk: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (grp in chunk.chunked(3)) coroutineScope {
            grp.map { s -> async { callRetry(Glossary.pre(s))?.trim()?.takeIf { it.isNotBlank() }?.let { r -> synchronized(out) { out[s] = r } } } }.awaitAll()
        }
        return out
    }

    private fun seg(j: JSONArray, i: Int, k: Int): String {
        val a = j.optJSONArray(i) ?: return ""
        return if (a.isNull(k)) "" else a.optString(k, "")
    }

    /** จับคู่คำแปลกับบรรทัดต้นฉบับจากข้อความต้นฉบับที่ Google ส่งกลับมาในแต่ละ segment */
    private fun lines(j: JSONArray): List<String> {
        val out = ArrayList<String>(); val cur = StringBuilder()
        for (i in 0 until j.length()) {
            cur.append(seg(j, i, 0))
            if (seg(j, i, 1).endsWith("\n")) { out.add(cur.toString().trim()); cur.setLength(0) }
        }
        out.add(cur.toString().trim())
        return out
    }

    private fun joinAll(j: JSONArray) = buildString { for (i in 0 until j.length()) append(seg(j, i, 0)) }

    private fun callRetry(q: String): String? = call(q)?.let { joinAll(it) }

    private fun call(q: String): JSONArray? {
        val base = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=th&dt=t&ie=UTF-8&oe=UTF-8"
        val enc = URLEncoder.encode(q, "UTF-8")
        for (post in booleanArrayOf(true, false)) {
            var c: HttpURLConnection? = null
            var clean = false
            try {
                if (!post && enc.length > 3500) continue
                c = URL(if (post) base else "$base&q=$enc").openConnection() as HttpURLConnection
                c.connectTimeout = 2500; c.readTimeout = 4000
                c.setRequestProperty("User-Agent", UA)
                if (post) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    c.outputStream.use { it.write(("q=" + enc).toByteArray()) }
                }
                if (c.responseCode != 200) { lastErr = "HTTP ${c.responseCode}"; c.errorStream?.close(); clean = true; continue }
                val body = c.inputStream.bufferedReader().use { it.readText() }
                clean = true
                return JSONArray(body).getJSONArray(0)
            } catch (e: Exception) { lastErr = e.javaClass.simpleName }
            finally { if (!clean) c?.disconnect() }
        }
        return null
    }

    private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    // ---------------- Bing / Edge ----------------
    private fun edgeToken(force: Boolean): String? {
        val now = System.currentTimeMillis()
        val t = edgeTok
        if (!force && t != null && now < edgeExp) return t
        var c: HttpURLConnection? = null
        try {
            c = URL("https://edge.microsoft.com/translate/auth").openConnection() as HttpURLConnection
            c.connectTimeout = 2500; c.readTimeout = 3000; c.setRequestProperty("User-Agent", UA)
            if (c.responseCode != 200) { lastErr = "auth HTTP ${c.responseCode}"; return null }
            val tok = c.inputStream.bufferedReader().use { it.readText() }.trim()
            if (tok.length < 50) return null
            edgeTok = tok; edgeExp = now + 8 * 60_000L
            return tok
        } catch (e: Exception) { lastErr = e.javaClass.simpleName; return null }
        finally { c?.disconnect() }
    }

    private fun edge(chunk: List<String>): Map<String, String> {
        if (chunk.isEmpty()) return emptyMap()
        val body = JSONArray().also { a -> chunk.forEach { a.put(JSONObject().put("Text", Glossary.pre(it))) } }.toString()
        for (attempt in 0..1) {
            val tok = edgeToken(attempt == 1) ?: return emptyMap()
            var c: HttpURLConnection? = null
            try {
                c = URL("https://api-edge.cognitive.microsofttranslator.com/translate?from=en&to=th&api-version=3.0").openConnection() as HttpURLConnection
                c.connectTimeout = 2500; c.readTimeout = 5000; c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Authorization", "Bearer $tok")
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                if (code == 401) { edgeTok = null; c.errorStream?.close(); continue }
                if (code != 200) { lastErr = "Bing HTTP $code"; c.errorStream?.close(); return emptyMap() }
                val arr = JSONArray(c.inputStream.bufferedReader().use { it.readText() })
                if (arr.length() != chunk.size) return emptyMap()
                val out = HashMap<String, String>()
                for (i in chunk.indices) {
                    val t = arr.getJSONObject(i).getJSONArray("translations").getJSONObject(0).optString("text").trim()
                    if (t.isNotBlank()) out[chunk[i]] = t
                }
                return out
            } catch (e: Exception) { lastErr = e.javaClass.simpleName; return emptyMap() }
            finally { c?.disconnect() }
        }
        return emptyMap()
    }
}
