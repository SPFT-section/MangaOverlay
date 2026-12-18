package com.sunmind.mangaoverlay

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * อ่านข้อความจากกรอบที่ Context Sequencer หาไว้
 *
 * ตัวจับตำแหน่ง/แยกตัวอักษรเป็นของเราเอง (Scan.kt) จึงไม่ต้องใช้โมเดล ONNX เลย
 * ML Kit ใช้แค่อ่านตัวอักษรในภาพขาวดำที่ Scan.renderBlock ปั้นให้ (พื้นขาว ตัวดำ ไม่มีกรอบบอลลูน)
 * ซึ่งแม่นกว่าส่งภาพต้นฉบับทั้งหน้าไปอ่านมาก และเร็วเพราะอ่านเฉพาะกรอบที่มีตัวหนังสือจริง
 */
object Ocr {
    private val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val gate = Semaphore(3)

    private val junkRe = Regex("(?i)(https?:|www\\.|\\w\\.(com|net|org)\\b|@\\w)")
    private val noLetterRe = Regex("^[\\d\\s\\p{Punct}]+$")
    private val wordRe = Regex("[A-Za-z]+(?:'[A-Za-z]+)*")
    private val stop: Set<String> = ("a an the i me my mine we us our you your he him his she her it its they them their this that these those " +
        "am is are was were be been being do does did have has had will would shall should can could may might must " +
        "and or but if so as of at by for in on to up out off over into from with about than then there here when where who whom whose which what why how " +
        "not no yes oh ah uh um hey hmm well just very too also only even still already again ever never always all any some each every both more most much many " +
        "such own same other another few little lot lots now let get got go going gonna wanna gotta kinda dunno gotcha lemme gimme ya yo huh heh haha ahh ohh ugh argh " +
        "okay ok yeah yep nope please thanks thank sorry dont doesnt didnt isnt arent wasnt werent wont cant couldnt shouldnt wouldnt").split(' ').toHashSet()

    private fun opts() = ScanOpts(
        polarity = Prefs.polarity,
        k = Prefs.sens / 100.0,
        minH = Prefs.minH,
        maxHp = Prefs.maxHp,
        minParts = Prefs.minParts,
        minInk = Prefs.minInk,
        denoise = Prefs.denoise,
        validate = Prefs.validate,
        repair = Prefs.repair,
        textColor = Prefs.textColor,
        tol = Prefs.tol,
        order = Prefs.order,
        rtl = Prefs.rtl,
        colorLayer = Prefs.colorLayer,
        deskew = Prefs.deskew
    )

    private fun none() = Found(emptyList(), CompletableDeferred(emptyMap()))

    // Buf ของคอร์ Zig มาจากพูลรายขนาดและถือตลอดงานสแกน (คืนใน finally ของ scan)
    // จึงไม่ต้อง Mutex ครอบทั้งงานอีก — OverlayService ยังคุมลำดับ full/strip ด้วย busy อยู่ดี
    suspend fun run(bmp: Bitmap, scope: CoroutineScope, minTop: Int = 0, exclude: List<Rect> = emptyList()): Found =
        scan(bmp, scope, minTop, exclude)

    private suspend fun scan(bmp: Bitmap, scope: CoroutineScope, minTop: Int, exclude: List<Rect>): Found {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return none()

        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val scanned: ScanResult = try {
            withContext(Dispatchers.Default) { Scan.run(px, w, h, opts()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return none()
        }
        try {

        // เลือกเฉพาะกล่องที่อยู่ในภาพครบ ไม่ชิดขอบ (ชิดขอบ = ข้อความถูกตัด แปลแล้วผิด)
        var cutB = -1
        var cutT = -1
        val ex = exclude.map { Rect(it) }
        val blocks = ArrayList<Block>()
        for (b in scanned.blocks) {
            if (b.x0 <= 1 || b.x1 >= w - 1) continue
            if (b.y1 >= h - 2) {
                cutB = if (cutB < 0) b.y0 else min(cutB, b.y0)
                continue
            }
            if (b.y0 <= 1) {
                cutT = max(cutT, b.y1)
                continue
            }
            if (b.y0 < minTop) continue
            val br = Rect(b.x0, b.y0, b.x1, b.y1)
            if (ex.any { Rect.intersects(it, br) }) continue
            blocks.add(b)
            if (blocks.size >= 40) break
        }
        if (blocks.isEmpty()) return Found(emptyList(), CompletableDeferred(emptyMap()), cutB, cutT)

        val read = coroutineScope {
            blocks.map { b ->
                async(Dispatchers.Default) {
                    gate.withPermit {
                        val rb = Scan.renderBlock(scanned, b) ?: return@withPermit null
                        try {
                            val t = rec.process(InputImage.fromBitmap(rb, 0)).await()
                            val lines = t.textBlocks.flatMap { it.lines }
                            val conf = if (lines.isEmpty()) 0f else lines.map { it.confidence }.average().toFloat()
                            var s = clean(t.textBlocks.joinToString(" ") { it.text })
                            if (Prefs.fixIL) s = fixIL(s)
                            s = normalize(s)
                            if (s.isBlank() || junkRe.containsMatchIn(s) || noLetterRe.matches(s) || isGarbage(s, conf)) null
                            else Pair(s, conf)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        } finally {
                            rb.recycle()
                        }
                    }
                }
            }.awaitAll()
        }

        val read3 = ArrayList<Triple<Block, String, Float>>()
        for (i in blocks.indices) {
            val r = read[i] ?: continue
            read3.add(Triple(blocks[i], r.first, r.second))
        }
        // กันแปลซ้ำ: บล็อกที่ทับกันและอ่านได้ข้อความเดียวกัน (หรือทับกันเกือบทั้งหมด) เก็บก้อนเดียว
        // เกิดบ่อยเมื่อกรอบถูกตัดที่ขอบจอแล้วสแกนแถบใหม่ทับ หรือ dark/light จับข้อความเดียวกัน
        val kept = ArrayList<Triple<Block, String, Float>>()
        val drop = BooleanArray(read3.size)
        val area = LongArray(read3.size) { i ->
            val b = read3[i].first
            (b.x1 - b.x0).toLong() * (b.y1 - b.y0)
        }
        for (i in read3.indices.sortedByDescending { area[it] }) {
            if (drop[i]) continue
            for (j in read3.indices) {
                if (j == i || drop[j] || area[j] > area[i]) continue
                val a = read3[i].first; val b = read3[j].first
                val ix = min(a.x1, b.x1) - max(a.x0, b.x0)
                val iy = min(a.y1, b.y1) - max(a.y0, b.y0)
                if (ix <= 0 || iy <= 0) continue
                val inter = ix.toLong() * iy
                val small = min(area[i], area[j])
                val same = key(read3[i].second) == key(read3[j].second)
                if (inter > 0.5 * small || (same && inter > 0.12 * small)) drop[j] = true
            }
        }
        for (i in read3.indices) if (!drop[i]) kept.add(read3[i])
        if (kept.isEmpty()) return Found(emptyList(), CompletableDeferred(emptyMap()), cutB, cutT)

        val texts = kept.map { it.second }.distinct()
        val tr = scope.async(Dispatchers.IO) {
            texts.zip(Translator.translate(texts)).toMap()
        }

        val items = withContext(Dispatchers.Default) {
            kept.mapNotNull { (b, text, conf) ->
                b.text = text
                b.conf = conf
                val built = Scan.buildItem(px, w, h, b, text, Prefs.eraseMode, Prefs.eraseR, Prefs.boxPad, Prefs.seamless) ?: return@mapNotNull null
                Item(built.r, text, built.bg, built.ink, built.patch, built.pad, built.quadNorm, built.persp)
            }
        }
        return Found(items, tr, cutB, cutT)
        } finally {
            Scan.release(scanned)
        }
    }

    /** คีย์เทียบข้อความ (ตัดช่องว่าง/วรรคตอน/ตัวพิมพ์) ใช้ตรวจว่าสองกรอบอ่านได้ข้อความเดียวกัน */
    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** แก้ที่ OCR อ่านผิดบ่อยในฟอนต์มังงะ */
    private fun clean(s0: String): String {
        var s = s0.replace("-\n", "").replace("\n", " ")
            .replace('\u2019', '\'').replace('\u2018', '\'')
            .replace('\u201C', '"').replace('\u201D', '"')
            .replace('|', 'I')
        s = s.replace(Regex("(?<=[A-Z])0(?![0-9])|(?<![0-9A-Za-z])0(?=[A-Z])"), "O")
        s = s.replace(Regex("(?<=[A-Z])1(?=[A-Z])"), "I")
        s = s.replace(Regex("(?i)(?<=[a-z])\\s*'\\s*(?=(?:t|s|m|d|ll|re|ve)\\b)"), "'")
        s = s.replace(Regex("\\s+"), " ").trim()
        // ตัวพิมพ์ใหญ่ล้วน: "l" ตัวเล็กกลางคำใหญ่คือ I ที่ OCR อ่านผิด (lT'S, WlLL)
        val rest = s.filter { it.isLetter() && it != 'l' }
        if ('l' in s && rest.length >= 2 && rest.count { it.isUpperCase() } >= rest.length * 0.8) s = s.replace('l', 'I')
        return s
    }

    /** แก้ 1/l/I/| จากบริบทคำ (เหมือน fixIL ใน HTML) */
    private fun fixIL(text: String): String {
        val letters = text.filter { it.isLetter() }
        val lineUpper = letters.length >= 3 && letters == letters.uppercase()
        val hasDigit = text.any { it in "02-9" }
        return Regex("\\S+").replace(text) { m ->
            val tok = m.value
            if (tok.none { it == '1' || it == 'l' || it == 'I' }) return@replace tok
            val others = tok.filter { it.isLetter() && it != 'l' && it != 'I' }
            val aloneOnly = tok.all { it == '1' || it == 'l' || it == 'I' }
            val mode = when {
                others.any { it.isLowerCase() } -> "lower"
                others.any { it.isUpperCase() } -> "upper"
                aloneOnly && lineUpper && !hasDigit -> "upper"
                else -> null
            } ?: return@replace tok
            val pick = if (mode == "upper") 'I' else 'l'
            val sb = StringBuilder()
            for (i in tok.indices) {
                val c = tok[i]
                when {
                    c == 'l' || c == 'I' -> sb.append(pick)
                    c == '1' || c == '|' -> {
                        val near = (i > 0 && tok[i - 1].isLetter()) || (i + 1 < tok.length && tok[i + 1].isLetter())
                        sb.append(if (aloneOnly || near) pick else c)
                    }
                    else -> sb.append(c)
                }
            }
            sb.toString()
        }
    }

    /** ตัวพิมพ์ใหญ่ล้วน -> sentence case ให้ Google แปลแม่นขึ้น */
    private fun normalize(s: String): String {
        val l = s.filter { it.isLetter() }
        if (l.length < 3 || l.count { it.isUpperCase() } < l.length * 0.8) return s
        val sb = StringBuilder()
        var cap = true
        for (ch in s.lowercase()) {
            if (cap && ch.isLetter()) { sb.append(ch.uppercaseChar()); cap = false } else sb.append(ch)
            if (ch == '.' || ch == '!' || ch == '?') cap = true
        }
        var t = sb.toString().replace(Regex("\\bi\\b"), "I").replace(Regex("\\bi'"), "I'")
        if (Dict.ready()) t = wordRe.replace(t) { m ->
            val w = m.value
            val base = w.substringBefore('\'')
            if (base.length < 3 || base.lowercase() in stop || w.lowercase() in stop || w[0].isUpperCase() || Dict.lookup(base) != null) w
            else w.replaceFirstChar { it.uppercaseChar() }
        }
        return t
    }

    /** ผล OCR ที่เป็นขยะ (ไม่มีตัวอักษรจริง/มั่นใจต่ำมาก/อักษรเดี่ยว) */
    private fun isGarbage(text: String, conf: Float): Boolean {
        if (!Prefs.dropGarbage) return false
        val t = text.replace(Regex("\\s+"), "")
        val alnum = t.count { it.isLetterOrDigit() }
        if (alnum == 0 || alnum < 0.5 * t.length) return true
        if (conf < 0.25f) return true
        if (alnum <= 2 && conf < 0.6f) return true
        // เสียงประกอบแบบยืดตัวอักษร (AAAAAAGH): ตัวอักษรเด่นเกิน 70% และยาวตั้งแต่ 7 ตัว
        val letters = t.filter { it.isLetter() }
        if (letters.length >= 7) {
            val dom = letters.groupingBy { it.lowercaseChar() }.eachCount().values.max()
            if (dom > 0.70 * letters.length) return true
        }
        return false
    }
}

private suspend fun <T> Task<T>.await(): T = kotlinx.coroutines.suspendCancellableCoroutine { c ->
    addOnSuccessListener { c.resume(it) }.addOnFailureListener { c.resumeWithException(it) }
}
