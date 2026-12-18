package com.sunmind.mangaoverlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Context Sequencer engine — พอร์ตจาก Context_Sequencer_v6 (Zig/WASM + JS) มาเป็น Kotlin ล้วน
 *
 * ทำงานแบบไม่ใช้โมเดล AI เลย: แยกตัวอักษรด้วย Sauvola / ระยะสี -> connected components ->
 * รวมเป็นบรรทัด/กล่องตามรูปทรง -> เรียงลำดับการอ่าน -> สร้างมาสก์ไว้ลบตัวอักษรเดิม
 * ทุกขั้นทำงานบนพิกเซลโดยตรง จึงเร็วและทำงานออฟไลน์ได้
 */
class Comp(
    val id: Int,
    val pol: String,
    var area: Int,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    var w: Int = 0,
    var h: Int = 0
) {
    /** ตัวอักษรขนาดจอแสดง (ใหญ่กว่า maxH ปกติ) — มาจากชั้น big ของ classify */
    var big: Boolean = false
    /** กรอบในเฟรมที่หมุนตามมุมของกลุ่ม (ru0,rv0)-(ru1,rv1) ใช้ตอนจัดกลุ่มบรรทัดเอียง */
    var ru0: Int = 0; var rv0: Int = 0; var ru1: Int = 0; var rv1: Int = 0
}

class Layer(val mask: ByteArray, val labels: IntArray, val count: Int, val src: IntArray)

class GlyphSet(
    val glyphs: MutableList<Comp>, val marks: MutableList<Comp>,
    val big: MutableList<Comp> = ArrayList()
)

class Line(
    var pol: String,
    val glyphs: MutableList<Comp>,
    val marks: MutableList<Comp>,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    var h: Int,
    val layer: Layer
) {
    /** มุมเอียงของบรรทัด (องศา, 0 = แนวนอน) และกรอบในเฟรมหมุน (u,v) */
    var angleDeg: Float = 0f
    var u0: Int = 0; var v0: Int = 0; var u1: Int = 0; var v1: Int = 0
}

class Block(
    var pol: String,
    val lines: MutableList<Line>,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    val layer: Layer
) {
    var text: String = ""
    var conf: Float = -1f
    /** มุมเอียงหลักของบล็อก (องศา) */
    var angleDeg: Float = 0f
    /** แท็กสามมิติ: มุมสี่เหลี่ยมมุมฉากของระนาบข้อความ TL,TR,BR,BL ในพิกัดภาพ (8 ค่า) หรือ null */
    var quad: FloatArray? = null
    /** คะแนนเปอร์สเปกทีฟ: อัตราส่วนด้านตรงข้ามต่างกันมากสุด (0 = สี่เหลี่ยมผืนผ้าเป๊ะ) */
    var persp: Float = 0f
}

class ScanResult(val gray: ByteArray, val w: Int, val h: Int, val blocks: List<Block>) {
    /** Buf ที่ถือระหว่างใช้ผลนี้อยู่ (labels/mask ชี้เข้า Buf) — ต้องคืนพูลหลังใช้เสร็จ */
    var buf: Native.Buf? = null
}

data class ScanOpts(
    val polarity: String = "both",
    val k: Double = 0.2,
    val minH: Int = 8,
    val maxHp: Int = 12,
    val minParts: Int = 2,
    val minInk: Int = 40,
    val denoise: Boolean = true,
    val validate: Boolean = true,
    val repair: Boolean = true,
    val autoDark: Boolean = true,
    val textColor: Int = 0xFFFFFF,
    val tol: Int = 110,
    val darkT: Int = 95,
    val maxGap: Int = 14,
    val repairDir: String = "both",
    val lineGap: Double = 1.2,
    val blockGap: Double = 1.5,
    val order: String = "rows",
    val rtl: Boolean = true,
    /** ชั้นจับข้อความด้วยระยะสี (ไล่เฉด/สีล้วน) ในโหมด auto */
    val colorLayer: Boolean = true,
    /** จัดกลุ่ม/แกะข้อความเอียง (deskew) รายกลุ่มใกล้เคียง */
    val deskew: Boolean = true
)

/** ภาพกรอบที่ลบตัวอักษรเดิมแล้ว + ตำแหน่ง/สีที่ใช้วางคำแปล + แท็กสามมิติ (quad normalize เทียบกรอบ patch) */
class Built(
    val r: Rect, val text: String, val bg: Int, val ink: Int, val patch: Bitmap?, val pad: Int,
    val quadNorm: FloatArray? = null, val persp: Float = 0f
)

object Scan {
    // ---------------------------------------------------------------- entry
    /** คืนผลพร้อม Buf ที่ถือไว้ใน ScanResult.buf — ผู้เรียกต้อง Scan.release(result) เมื่อใช้ layer เสร็จ */
    fun run(px: IntArray, w: Int, h: Int, o: ScanOpts): ScanResult = analyze(px, w, h, o)

    fun release(r: ScanResult) {
        r.buf?.let { Native.Pool.release(it) }
        r.buf = null
    }

    private fun analyze(px: IntArray, w: Int, h: Int, o: ScanOpts): ScanResult {
        val gray = toGray(px)
        val maxH = max(o.minH * 3, (w * o.maxHp / 100.0).roundToInt())
        var src = px
        val buf = if (Native.ok) Native.Pool.acquire(w, h) else null
        try {
            // รายการเตรียมไว้ก่อน: (ขั้วสี, หน้ากาก, label map, ชุดตัวอักษร) — dropHoles ต้องเห็นทุกชุดก่อนจัดบรรทัด
            class Prep(val pol: String, val mask: ByteArray, val labels: IntArray, val count: Int, val set: GlyphSet)
            val preps = ArrayList<Prep>()

            fun prep(pol: String, mask: ByteArray, labels: IntArray) {
                val cc = connectedComponents(mask, w, h, pol, labels, buf)
                preps.add(Prep(pol, mask, cc.labels, cc.comps.size, classify(cc.comps, o.minH, maxH, w)))
            }

            if (o.polarity == "color") {
                if (o.repair) {
                    val darkT = if (o.autoDark) autoDarkThreshold(px, gray, w, h, o.textColor, o.tol, o.minH, maxH, buf) ?: o.darkT else o.darkT
                    // ลบเส้นเข้มทับได้เฉพาะเมื่อตัวอักษรสว่างกว่าเส้นชัดเจน
                    if (luma(o.textColor) >= darkT + 60) {
                        src = inpaintDarkLines(px, w, h, darkT, o.maxGap, o.repairDir, gray)
                    }
                }
                prep("color", colorMask(src, w * h, o.textColor, o.tol), buf?.labelsA ?: IntArray(w * h))
            } else {
                val win = max(25, (w / 24.0).roundToInt()) or 1
                val want = if (o.polarity == "dark" || o.polarity == "light") o.polarity else null
                val m = adaptiveMasks(gray, w, h, win, o.k, 12, want, buf)
                var slot = 0
                if (want != "light" && m.first != null) {
                    prep("dark", m.first!!, if (buf != null) buf!!.labelsA else IntArray(w * h)); slot++
                }
                if (want != "dark" && m.second != null) {
                    prep("light", m.second!!, if (buf != null) (if (slot == 0) buf!!.labelsA else buf!!.labelsB) else IntArray(w * h)); slot++
                }
                // ชั้นระยะสี (ข้อความไล่เฉด/สีล้วนที่ luma มองไม่เห็น) — เฉพาะโหมด auto
                if (want == null && o.colorLayer) {
                    val cm = colorAdaptiveMasks(px, w, h, win, buf)
                    prep("colorA", cm, buf?.labelsC ?: IntArray(w * h))
                }
            }
            dropHoles(preps.map { it.set })

            var lines: MutableList<Line> = ArrayList()
            for (p in preps) {
                val layer = Layer(p.mask, p.labels, p.count, src)
                lines.addAll(buildLines(p.set, p.pol, maxH, o.lineGap, layer, o.deskew))
            }
            lines = lines.filter { it.glyphs.size + it.marks.size >= o.minParts }.toMutableList()
            lines = resolvePolarity(lines).toMutableList()
            if (o.validate) lines = validateLines(lines, gray, w, h, o.minInk).toMutableList()
            if (o.denoise) lines = denoiseLines(lines).toMutableList()
            val blocks = dedupeBlocks(readingOrder(buildBlocks(lines, o.blockGap), o.order, o.rtl))
            for (b in blocks) tagQuad(b)
            return ScanResult(gray, w, h, blocks).also { it.buf = buf }
        } catch (t: Throwable) {
            buf?.let { Native.Pool.release(it) }
            throw t
        }
    }

    // ---------------------------------------------------------------- pixels
    fun toGray(px: IntArray): ByteArray {
        val out = ByteArray(px.size)
        if (Native.ok) { Native.gray(px, out); return out }
        for (i in px.indices) {
            val c = px[i]
            out[i] = ((((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000).toByte()
        }
        return out
    }

    fun luma(c: Int): Double = (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000.0

    /** Sauvola แบบเลื่อนหน้าต่าง เก็บผลรวม O(width) : ได้ทั้งตัวเข้มและตัวสว่างในรอบเดียว */
    private fun adaptiveMasks(gray: ByteArray, w: Int, h: Int, win: Int, k: Double, minContrast: Int, want: String?, buf: Native.Buf?): Pair<ByteArray?, ByteArray?> {
        val wantD = want != "light"
        val wantL = want != "dark"
        if (Native.ok && buf != null) {
            val b = buf
            val d = if (wantD) b.dark else null
            val l = if (wantL) b.light else null
            Native.adaptive(gray, w, h, win, k, minContrast, wantD, wantL, d, l, b.col)
            return Pair(d, l)
        }
        val r = win shr 1
        val dark = if (wantD) ByteArray(w * h) else null
        val light = if (wantL) ByteArray(w * h) else null
        val col = DoubleArray(w)
        val colSq = DoubleArray(w)

        fun addRow(y: Int, sign: Int) {
            var i = y * w
            for (x in 0 until w) {
                val v = gray[i].toInt() and 255
                col[x] += sign * v
                colSq[x] += sign * v.toDouble() * v
                i++
            }
        }

        for (y in 0..min(r, h - 1)) addRow(y, 1)
        for (y in 0 until h) {
            if (y > 0) {
                if (y + r < h) addRow(y + r, 1)
                if (y - r - 1 >= 0) addRow(y - r - 1, -1)
            }
            val rows = min(h - 1, y + r) - max(0, y - r) + 1
            var s = 0.0
            var sq = 0.0
            for (x in 0..min(r, w - 1)) { s += col[x]; sq += colSq[x] }
            var i = y * w
            for (x in 0 until w) {
                if (x > 0) {
                    if (x + r < w) { s += col[x + r]; sq += colSq[x + r] }
                    if (x - r - 1 >= 0) { s -= col[x - r - 1]; sq -= colSq[x - r - 1] }
                }
                val n = (rows * (min(w - 1, x + r) - max(0, x - r) + 1)).toDouble()
                val m = s / n
                val sd = sqrt(max(0.0, sq / n - m * m))
                val f = 1 + k * (sd / 128 - 1)
                val v = gray[i].toInt() and 255
                if (wantD && v < m * f && m - v > minContrast) dark!![i] = 1
                if (wantL) {
                    val iv = 255 - v
                    val im = 255 - m
                    if (iv < im * f && im - iv > minContrast) light!![i] = 1
                }
                i++
            }
        }
        return Pair(dark, light)
    }

    private fun colorMask(px: IntArray, n: Int, color: Int, tol: Int): ByteArray {
        val mask = ByteArray(n)
        if (Native.ok) {
            Native.colorMask(px, mask, (color shr 16) and 255, (color shr 8) and 255, color and 255, tol * tol)
            return mask
        }
        val r = (color shr 16) and 255
        val g = (color shr 8) and 255
        val b = color and 255
        val t2 = tol.toLong() * tol
        for (i in 0 until n) {
            val c = px[i]
            val dr = ((c shr 16) and 255) - r
            val dg = ((c shr 8) and 255) - g
            val db = (c and 255) - b
            if (dr.toLong() * dr + dg.toLong() * dg + db.toLong() * db <= t2) mask[i] = 1
        }
        return mask
    }

    /** connected components 8 ทิศ แบบ two-pass union-find (label เรียงตามพิกเซลแรก) */
    private class CC(val labels: IntArray, val comps: List<Comp>)

    private fun connectedComponents(mask: ByteArray, w: Int, h: Int, pol: String, labels: IntArray, buf: Native.Buf?): CC {
        if (Native.ok && buf != null) {
            val b = buf
            val cnt = Native.ccl(mask, w, h, labels, b.stats, b.parent, b.ids, Native.Buf.CAP)
            val comps = ArrayList<Comp>(cnt)
            for (k in 0 until cnt) {
                val o = k * 5
                val area = b.stats[o]
                val x0 = b.stats[o + 1]
                val y0 = b.stats[o + 2]
                val x1 = b.stats[o + 3]
                val y1 = b.stats[o + 4]
                comps.add(Comp(k + 1, pol, area, x0, y0, x1, y1, x1 - x0, y1 - y0))
            }
            return CC(labels, comps)
        }
        val n = w * h
        val parent = IntArray(((w + 1) shr 1) * ((h + 1) shr 1) + 2)
        var next = 1

        fun find(a0: Int): Int {
            var a = a0
            while (parent[a] != a) {
                parent[a] = parent[parent[a]]
                a = parent[a]
            }
            return a
        }

        fun join(a0: Int, b0: Int): Int {
            var a = find(a0)
            var b = find(b0)
            if (a < b) parent[b] = a else if (b < a) parent[a] = b
            return if (a < b) a else b
        }

        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (mask[i] == 0.toByte()) { i++; continue }
                var l = if (x > 0) labels[i - 1] else 0
                if (y > 0) {
                    val up = i - w
                    val nn = labels[up]
                    if (nn != 0) {
                        l = if (l != 0) join(l, nn) else nn
                    } else {
                        val nw = if (x > 0) labels[up - 1] else 0
                        val ne = if (x < w - 1) labels[up + 1] else 0
                        if (nw != 0) l = if (l != 0) join(l, nw) else nw
                        if (ne != 0) l = if (l != 0) join(l, ne) else ne
                    }
                }
                if (l == 0) { l = next; parent[next] = next; next++ }
                labels[i] = l
                i++
            }
        }

        val ids = IntArray(next)
        val comps = ArrayList<Comp>()
        i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = labels[i]
                if (p != 0) {
                    val r = find(p)
                    val id = ids[r]
                    val c: Comp
                    if (id == 0) {
                        c = Comp(comps.size + 1, pol, 0, x, y, x, y)
                        ids[r] = c.id
                        comps.add(c)
                    } else c = comps[id - 1]
                    labels[i] = c.id
                    c.area++
                    if (x < c.x0) c.x0 = x
                    if (x > c.x1) c.x1 = x
                    c.y1 = y
                }
                i++
            }
        }
        for (c in comps) {
            c.x1++
            c.y1++
            c.w = c.x1 - c.x0
            c.h = c.y1 - c.y0
        }
        return CC(labels, comps)
    }

    private fun classify(comps: List<Comp>, minH: Int, maxH: Int, w: Int): GlyphSet {
        val glyphs = ArrayList<Comp>()
        val marks = ArrayList<Comp>()
        val big = ArrayList<Comp>()
        val bigMax = max(maxH, max(w * 30 / 100, minH * 6))
        for (c in comps) {
            if (c.area < 4) continue
            if (c.h > maxH) {
                // ชั้นจอแสดง: ตัวใหญ่ (พาดหัว/SFX) เก็บแยกถ้าไม่ใหญ่เกินจริงและไม่แบน
                if (c.h <= bigMax && c.w <= bigMax * 3 && c.area >= 80) {
                    val fill = c.area.toDouble() / max(1, c.w * c.h)
                    if (fill in 0.18..0.95 && c.w.toDouble() / c.h <= 12) {
                        c.big = true
                        big.add(c)
                    }
                }
                continue
            }
            if (c.w > maxH * 6) continue
            if (c.h >= minH) {
                val fill = c.area.toDouble() / (c.w * c.h)
                if (c.w.toDouble() / c.h > 12 || (fill < 0.08 && c.h > 20)) continue
                glyphs.add(c)
            } else if (c.w <= maxH) marks.add(c)
        }
        return GlyphSet(glyphs, marks, big)
    }

    /** หน้ากากรวมระยะสีเฉพาะที่ (ค่าเริ่มต้นเดียวกับ ztest2: minDist 48, minLuma 14) */
    private fun colorAdaptiveMasks(px: IntArray, w: Int, h: Int, win: Int, buf: Native.Buf?): ByteArray {
        if (Native.ok && buf != null) {
            Native.colorAdaptive(px, w, h, win, 48, 14, null, null, buf.colC, buf.maskC)
            return buf.maskC
        }
        val n = w * h
        val dark = ByteArray(n)
        val light = ByteArray(n)
        val r = win shr 1
        val colR = DoubleArray(w); val colG = DoubleArray(w); val colB = DoubleArray(w)
        fun addRowC(y: Int, sign: Int) {
            var i = y * w
            for (x in 0 until w) {
                val c = px[i]
                colR[x] += sign * ((c shr 16) and 255)
                colG[x] += sign * ((c shr 8) and 255)
                colB[x] += sign * (c and 255)
                i++
            }
        }
        val d2min = 48*48; val d2strong = 4*d2min
        for (y in 0..min(r, h - 1)) addRowC(y, 1)
        for (y in 0 until h) {
            if (y > 0) {
                if (y + r < h) addRowC(y + r, 1)
                if (y - r - 1 >= 0) addRowC(y - r - 1, -1)
            }
            val rows = min(h - 1, y + r) - max(0, y - r) + 1
            var sR = 0.0; var sG = 0.0; var sB = 0.0
            for (x in 0..min(r, w - 1)) { sR += colR[x]; sG += colG[x]; sB += colB[x] }
            var i = y * w
            for (x in 0 until w) {
                if (x > 0) {
                    if (x + r < w) { sR += colR[x + r]; sG += colG[x + r]; sB += colB[x + r] }
                    if (x - r - 1 >= 0) { sR -= colR[x - r - 1]; sG -= colG[x - r - 1]; sB -= colB[x - r - 1] }
                }
                val nn = rows * (min(w - 1, x + r) - max(0, x - r) + 1)
                val mr = sR / nn; val mg = sG / nn; val mb = sB / nn
                val c = px[i]
                val pr = ((c shr 16) and 255).toDouble(); val pg = ((c shr 8) and 255).toDouble(); val pb = (c and 255).toDouble()
                val dr = pr - mr; val dg2 = pg - mg; val db = pb - mb
                val dist2 = dr*dr + dg2*dg2 + db*db
                if (dist2 > d2min) {
                    val lm = (mr*299 + mg*587 + mb*114) / 1000.0
                    val lp = (pr*299 + pg*587 + pb*114) / 1000.0
                    if (abs(lp - lm) > 14 || dist2 > d2strong) {
                        if (lp < lm) dark[i] = 1 else light[i] = 1
                    }
                }
                i++
            }
        }
        for (i in 0 until n) if (dark[i].toInt() != 0 || light[i].toInt() != 0) dark[i] = 1
        return dark
    }

    /** ตัดรูในตัวอักษร (O, D, A) ที่โผล่ในอีกขั้วสี */
    private fun dropHoles(sets: List<GlyphSet>) {
        if (sets.size < 2) return
        val dead = HashSet<Comp>()

        fun inside(a: Comp, b: Comp) = a.x0 >= b.x0 && a.y0 >= b.y0 && a.x1 <= b.x1 && a.y1 <= b.y1 &&
            a.w.toLong() * a.h < b.w.toLong() * b.h * 0.8

        fun key(gx: Int, gy: Int): Long = (gx.toLong() shl 32) or (gy.toLong() and 0xffffffffL)

        for (pair in listOf(0 to 1, 1 to 0)) {
            val inner = sets[pair.first]
            val outer = sets[pair.second]
            val grid = HashMap<Long, MutableList<Comp>>()
            for (c in inner.glyphs + inner.marks + inner.big) {
                grid.getOrPut(key(c.x0 / 64, c.y0 / 64)) { ArrayList() }.add(c)
            }
            val children = HashMap<Comp, MutableList<Comp>>()
            for (b in outer.glyphs + outer.big) {
                val found = ArrayList<Comp>()
                for (gy in (b.y0 / 64)..(b.y1 / 64)) {
                    for (gx in (b.x0 / 64)..(b.x1 / 64)) {
                        grid[key(gx, gy)]?.forEach { if (inside(it, b)) found.add(it) }
                    }
                }
                if (found.isNotEmpty()) children[b] = found
            }
            for ((b, found) in children) {
                if (found.count { it.area >= 12 } >= 4) dead.add(b) else found.forEach { dead.add(it) }
            }
        }
        for (s in sets) {
            s.glyphs.removeAll(dead)
            s.marks.removeAll(dead)
            s.big.removeAll(dead)
        }
    }

    // ---------------------------------------------------------------- lines
    private fun bbox(items: List<Comp>): IntArray {
        if (items.isEmpty()) return intArrayOf(0, 0, 0, 0)
        var x0 = Int.MAX_VALUE
        var y0 = Int.MAX_VALUE
        var x1 = 0
        var y1 = 0
        for (c in items) {
            if (c.x0 < x0) x0 = c.x0
            if (c.y0 < y0) y0 = c.y0
            if (c.x1 > x1) x1 = c.x1
            if (c.y1 > y1) y1 = c.y1
        }
        return intArrayOf(x0, y0, x1, y1)
    }

    private fun quantile(values: List<Int>, q: Double): Int {
        if (values.isEmpty()) return 0
        val s = values.sorted()
        return s[min(s.size - 1, floor(s.size * q).toInt())]
    }

    private fun overlapX(a: Line, b: Line) = min(a.x1, b.x1) - max(a.x0, b.x0)
    private fun overlapY(a: Line, b: Line) = min(a.y1, b.y1) - max(a.y0, b.y0)

    private fun makeLine(glyphs: MutableList<Comp>, pol: String, layer: Layer): Line {
        val b = bbox(glyphs)
        return Line(pol, glyphs, ArrayList(), b[0], b[1], b[2], b[3], quantile(glyphs.map { it.h }, 0.7), layer)
    }

    /** รวมกลุ่มใกล้เคียงกัน (ขยายกรอบ bbox อีก maxH ทั้งสองแกนแล้วทับกัน) เพื่อประมาณมุมรายกลุ่ม */
    private fun clusterGlyphs(glyphs: List<Comp>, maxH: Int): List<List<Comp>> {
        val g = glyphs.sortedBy { it.x0 }
        val uf = IntArray(g.size) { it }
        fun find(a0: Int): Int {
            var a = a0
            while (uf[a] != a) { uf[a] = uf[uf[a]]; a = uf[a] }
            return a
        }
        fun join(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra != rb) uf[ra] = rb
        }
        for (i in g.indices) {
            var j = i + 1
            while (j < g.size && g[j].x0 - g[i].x1 <= maxH) {
                val a = g[i]; val b = g[j]
                val gapY = max(a.y0, b.y0) - min(a.y1, b.y1)
                if (gapY <= maxH) join(i, j)
                j++
            }
        }
        val groups = HashMap<Int, MutableList<Comp>>()
        for (i in g.indices) groups.getOrPut(find(i)) { ArrayList() }.add(g[i])
        return groups.values.toList()
    }

    /**
     * ประมาณมุมเอียงของกลุ่มจากความชันเพื่อนบ้านขวาที่ใกล้ที่สุด (ระยะยุคลิด) ของแต่ละตัว
     * prototype ใน tools/angle_proto.py: แนวนอนถูกปฏิเสธ, เอียง ±25° กู้ได้, ปนกันถูกปฏิเสธด้วย MAD
     */
    private fun estimateAngleDeg(glyphs: List<Comp>, maxH: Int): Float {
        if (glyphs.size < 8) return 0f
        val gs = glyphs.sortedBy { (it.x0 + it.x1) / 2.0 }
        val slopes = ArrayList<Double>()
        for (i in gs.indices) {
            val a = gs[i]
            val ax = (a.x0 + a.x1) / 2.0; val ay = (a.y0 + a.y1) / 2.0
            var bestD = Double.MAX_VALUE; var bdx = 0.0; var bdy = 0.0; var found = false
            var j = i + 1
            while (j < gs.size) {
                val b = gs[j]
                val dx = (b.x0 + b.x1) / 2.0 - ax
                if (dx > 3.0 * maxH) break
                if (dx > 0.25 * maxH && max(a.h, b.h) <= min(a.h, b.h) * 2.5) {
                    val dy = (b.y0 + b.y1) / 2.0 - ay
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD) { bestD = d2; bdx = dx; bdy = dy; found = true }
                }
                j++
            }
            if (found && abs(bdy) <= 1.1 * maxH && bdx > 0) slopes.add(bdy / bdx)
        }
        if (slopes.size < 8) return 0f
        val med = slopes.sorted()[slopes.size / 2]
        val mad = slopes.map { abs(it - med) }.sorted()[slopes.size / 2]
        val ang = Math.toDegrees(kotlin.math.atan(med))
        val madDeg = abs(Math.toDegrees(kotlin.math.atan(med + mad) - kotlin.math.atan(med)))
        return if (abs(ang) >= 4.0 && madDeg <= 3.5) ang.toFloat() else 0f
    }

    /** คำนวณกรอบหมุน (u,v) ของตัวอักษรตามมุมองศา; มุม 0 = กรอบแกนปกติ */
    private fun rotFrame(c: Comp, angDeg: Float) {
        if (angDeg == 0f) {
            c.ru0 = c.x0; c.rv0 = c.y0; c.ru1 = c.x1; c.rv1 = c.y1
            return
        }
        val th = Math.toRadians(angDeg.toDouble())
        val cos = kotlin.math.cos(th); val sin = kotlin.math.sin(th)
        val cx = (c.x0 + c.x1) / 2.0; val cy = (c.y0 + c.y1) / 2.0
        val u = cx * cos + cy * sin
        val v = -cx * sin + cy * cos
        val wr = c.w * abs(cos) + c.h * abs(sin)
        val hr = c.w * abs(sin) + c.h * abs(cos)
        c.ru0 = (u - wr / 2).roundToInt(); c.ru1 = (u + wr / 2).roundToInt()
        c.rv0 = (v - hr / 2).roundToInt(); c.rv1 = (v + hr / 2).roundToInt()
    }

    private fun buildLines(set: GlyphSet, pol: String, maxH: Int, lineGap: Double, layer: Layer, deskew: Boolean): List<Line> {
        val allGlyphs = ArrayList<Comp>(set.glyphs.size + set.big.size)
        allGlyphs.addAll(set.glyphs); allGlyphs.addAll(set.big)
        val lines = ArrayList<Line>()
        if (allGlyphs.isNotEmpty()) {
            for (cluster in clusterGlyphs(allGlyphs, maxH)) {
                val ang = if (deskew) estimateAngleDeg(cluster, maxH) else 0f
                for (c in cluster) rotFrame(c, ang)
                val g = cluster.sortedBy { it.ru0 }
                val uf = IntArray(g.size) { it }
                fun find(a0: Int): Int {
                    var a = a0
                    while (uf[a] != a) { uf[a] = uf[uf[a]]; a = uf[a] }
                    return a
                }
                fun join(a: Int, b: Int) {
                    val ra = find(a); val rb = find(b)
                    if (ra != rb) uf[ra] = rb
                }
                for (i in g.indices) {
                    var j = i + 1
                    while (j < g.size && g[j].ru0 - g[i].ru1 <= lineGap * maxH) {
                        val a = g[i]; val b = g[j]
                        val ha = a.rv1 - a.rv0; val hb = b.rv1 - b.rv0
                        val small = min(ha, hb); val big = max(ha, hb)
                        val ovV = min(a.rv1, b.rv1) - max(a.rv0, b.rv0)
                        if (big <= small * 2.5 && ovV >= small * 0.5 && b.ru0 - a.ru1 <= lineGap * big) join(i, j)
                        j++
                    }
                }
                val groups = HashMap<Int, MutableList<Comp>>()
                for (i in g.indices) groups.getOrPut(find(i)) { ArrayList() }.add(g[i])
                for (grp in groups.values) {
                    val L = makeLine(grp, pol, layer)
                    L.angleDeg = ang
                    var u0 = Int.MAX_VALUE; var v0 = Int.MAX_VALUE; var u1 = 0; var v1 = 0
                    for (c in grp) {
                        if (c.ru0 < u0) u0 = c.ru0
                        if (c.rv0 < v0) v0 = c.rv0
                        if (c.ru1 > u1) u1 = c.ru1
                        if (c.rv1 > v1) v1 = c.rv1
                    }
                    L.u0 = u0; L.v0 = v0; L.u1 = u1; L.v1 = v1
                    lines.add(L)
                }
            }
        }

        // รวมแถวสระ/วรรณยุกต์ที่ตกเป็นบรรทัดแยก เข้ากับบรรทัดหลัก (เทียบในเฟรมเดียวกัน)
        fun loF(L: Line) = if (L.angleDeg != 0f) L.u0 else L.x0
        fun hiF(L: Line) = if (L.angleDeg != 0f) L.u1 else L.x1
        fun loV(L: Line) = if (L.angleDeg != 0f) L.v0 else L.y0
        fun hiV(L: Line) = if (L.angleDeg != 0f) L.v1 else L.y1
        fun sameFrame(a: Line, b: Line) = abs(a.angleDeg - b.angleDeg) < 1f
        lines.sortByDescending { it.h }
        val dead = HashSet<Line>()
        for (i in lines.size - 1 downTo 1) {
            val s = lines[i]
            val covered = s.glyphs.sumOf { it.w.toLong() }.toDouble() / max(1, hiF(s) - loF(s))
            val tiny = s.glyphs.size <= 2
            if (!tiny && covered >= 0.55) continue
            var best: Line? = null
            var bestGap = Double.MAX_VALUE
            for (j in 0 until i) {
                val L = lines[j]
                if (!sameFrame(s, L)) continue
                val gap = -(min(hiV(s), hiV(L)) - max(loV(s), loV(L))).toDouble()
                if (s.h < L.h * (if (tiny) 0.85 else 0.6) &&
                    loF(s) >= loF(L) - 0.8 * L.h && hiF(s) <= hiF(L) + 0.8 * L.h &&
                    gap <= 0.3 * L.h && gap < bestGap
                ) { best = L; bestGap = gap }
            }
            if (best != null) {
                best.marks.addAll(s.glyphs)
                dead.add(s)
            }
        }
        lines.removeAll(dead)

        for (m in set.marks) {
            val cx = (m.x0 + m.x1) / 2.0
            val cy = (m.y0 + m.y1) / 2.0
            var best: Line? = null
            var bestD = Double.MAX_VALUE
            for (L in lines) {
                val d: Double
                if (L.angleDeg != 0f) {
                    val th = Math.toRadians(L.angleDeg.toDouble())
                    val cos = kotlin.math.cos(th); val sin = kotlin.math.sin(th)
                    val eu = cx * cos + cy * sin
                    val ev = -cx * sin + cy * cos
                    if (eu < L.u0 - 0.8 * L.h || eu > L.u1 + 0.8 * L.h || ev < L.v0 - 0.6 * L.h || ev > L.v1 + 0.5 * L.h) continue
                    d = abs(ev - (L.v0 + L.v1) / 2.0)
                } else {
                    if (cx < L.x0 - 0.8 * L.h || cx > L.x1 + 0.8 * L.h || cy < L.y0 - 0.6 * L.h || cy > L.y1 + 0.5 * L.h) continue
                    d = abs(cy - (L.y0 + L.y1) / 2.0)
                }
                if (d < bestD) { best = L; bestD = d }
            }
            best?.marks?.add(m)
        }
        for (L in lines) {
            val all = ArrayList<Comp>(L.glyphs.size + L.marks.size)
            all.addAll(L.glyphs)
            all.addAll(L.marks)
            val b = bbox(all)
            L.x0 = b[0]; L.y0 = b[1]; L.x1 = b[2]; L.y1 = b[3]
            // กรอบเฟรมหมุนรวมวรรณยุกต์ด้วย (คำนวณตรงจากศูนย์กลาง ไม่พึ่งช่องชั่วคราวของ Comp)
            if (L.angleDeg != 0f) {
                val th = Math.toRadians(L.angleDeg.toDouble())
                val cos = kotlin.math.cos(th); val sin = kotlin.math.sin(th)
                var u0 = Int.MAX_VALUE; var v0 = Int.MAX_VALUE; var u1 = Int.MIN_VALUE; var v1 = Int.MIN_VALUE
                for (c in all) {
                    val ccx = (c.x0 + c.x1) / 2.0; val ccy = (c.y0 + c.y1) / 2.0
                    val u = ccx * cos + ccy * sin; val v = -ccx * sin + ccy * cos
                    val wr = c.w * abs(cos) + c.h * abs(sin)
                    val hr = c.w * abs(sin) + c.h * abs(cos)
                    u0 = min(u0, (u - wr / 2).roundToInt()); u1 = max(u1, (u + wr / 2).roundToInt())
                    v0 = min(v0, (v - hr / 2).roundToInt()); v1 = max(v1, (v + hr / 2).roundToInt())
                }
                if (u1 > u0) { L.u0 = u0; L.v0 = v0; L.u1 = u1; L.v1 = v1 }
            }
        }
        return lines
    }

    private fun overlapXComp(a: Comp, b: Comp) = min(a.x1, b.x1) - max(a.x0, b.x0)
    private fun overlapYComp(a: Comp, b: Comp) = min(a.y1, b.y1) - max(a.y0, b.y0)

    /** ถ้าสองขั้วสีได้บรรทัดซ้อนกัน เก็บอันที่มีตัวอักษรมากกว่า */
    private fun resolvePolarity(lines: List<Line>): List<Line> {
        val kept = ArrayList<Line>()
        val sorted = lines.sortedWith(compareByDescending<Line> { it.glyphs.size }.thenByDescending { (it.x1 - it.x0).toLong() * (it.y1 - it.y0) })
        for (L in sorted) {
            val areaL = (L.x1 - L.x0).toLong() * (L.y1 - L.y0)
            val clash = kept.any { K ->
                if (K.pol == L.pol) return@any false
                val ix = overlapX(K, L)
                val iy = overlapY(K, L)
                val areaK = (K.x1 - K.x0).toLong() * (K.y1 - K.y0)
                ix > 0 && iy > 0 && ix.toLong() * iy > 0.4 * min(areaK, areaL)
            }
            if (!clash) kept.add(L)
        }
        return kept
    }

    // ---------------------------------------------------------------- blocks
    private fun buildBlocks(lines: List<Line>, blockGap: Double): List<Block> {
        val ls = lines.sortedBy { it.y0 }
        val uf = IntArray(ls.size) { it }

        fun find(a0: Int): Int {
            var a = a0
            while (uf[a] != a) { uf[a] = uf[uf[a]]; a = uf[a] }
            return a
        }

        fun join(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) uf[ra] = rb
        }

        for (i in ls.indices) {
            for (j in i + 1 until ls.size) {
                val a = ls[i]
                val b = ls[j]
                if (a.pol != b.pol) continue
                val small = min(a.h, b.h)
                val big = max(a.h, b.h)
                val gap = b.y0 - a.y1
                val minWidth = min(a.x1 - a.x0, b.x1 - b.x0)
                if (big <= small * 1.8 && gap <= blockGap * big && gap >= -0.5 * small && overlapX(a, b) >= 0.25 * minWidth) join(i, j)
            }
        }
        val groups = HashMap<Int, MutableList<Line>>()
        for (i in ls.indices) groups.getOrPut(find(i)) { ArrayList() }.add(ls[i])
        return groups.values.map { items ->
            val sorted = items.sortedBy { it.y0 }.toMutableList()
            var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = 0; var y1 = 0
            for (l in sorted) { x0 = min(x0, l.x0); y0 = min(y0, l.y0); x1 = max(x1, l.x1); y1 = max(y1, l.y1) }
            Block(sorted[0].pol, sorted, x0, y0, x1, y1, sorted[0].layer).also { b ->
                // มุมหลักของบล็อก: มุมของบรรทัดแรกที่ไม่ใช่ศูนย์ ถ้ามี
                b.angleDeg = sorted.firstOrNull { it.angleDeg != 0f }?.angleDeg ?: 0f
            }
        }
    }

    /**
     * กันบล็อกซ้ำ: สองบล็อกที่ทับกันเกินครึ่งของบล็อกเล็กคือข้อความก้อนเดียวกัน
     * (เกิดได้เมื่อเส้นถูกแบ่งกลุ่มเป็นสองบล็อก หรือขั้วสีเดียวกันถูกจับซ้ำ) เก็บอันที่ใหญ่กว่า คงลำดับการอ่านเดิม
     */
    private fun dedupeBlocks(bs: List<Block>): List<Block> {
        if (bs.size <= 1) return bs
        val area = LongArray(bs.size) { (bs[it].x1 - bs[it].x0).toLong() * (bs[it].y1 - bs[it].y0) }
        val drop = BooleanArray(bs.size)
        for (i in bs.indices.sortedByDescending { area[it] }) {
            if (drop[i]) continue
            for (j in bs.indices) {
                if (j == i || drop[j] || area[j] > area[i]) continue
                val ix = min(bs[i].x1, bs[j].x1) - max(bs[i].x0, bs[j].x0)
                val iy = min(bs[i].y1, bs[j].y1) - max(bs[i].y0, bs[j].y0)
                if (ix <= 0 || iy <= 0) continue
                if (ix.toLong() * iy > 0.5 * min(area[i], area[j])) drop[j] = true
            }
        }
        return if (drop.any { it }) bs.filterIndexed { i, _ -> !drop[i] } else bs
    }

    /** Recursive XY-cut : ลำดับการอ่านคงที่ ทั้งหน้าคอมิกและหลายคอลัมน์ */
    private fun readingOrder(items: List<Block>, mode: String, rtl: Boolean): List<Block> {
        if (items.size <= 1) return items

        fun split(axis: Char): Pair<List<List<Block>>, List<Int>> {
            val sorted = items.sortedBy { if (axis == 'x') it.x0 else it.y0 }
            val groups = ArrayList<MutableList<Block>>()
            val gaps = ArrayList<Int>()
            var end = Int.MIN_VALUE
            for (it in sorted) {
                val lo = if (axis == 'x') it.x0 else it.y0
                val hi = if (axis == 'x') it.x1 else it.y1
                if (groups.isEmpty() || lo >= end) {
                    if (groups.isNotEmpty()) gaps.add(lo - end)
                    groups.add(ArrayList())
                }
                groups[groups.size - 1].add(it)
                end = max(end, hi)
            }
            return Pair(groups, gaps)
        }

        fun recurse(gs: List<List<Block>>): List<Block> = gs.flatMap { readingOrder(it, mode, rtl) }

        val cols = split('x')
        val colGroups = if (rtl) cols.first.reversed() else cols.first
        val rows = split('y')
        if (mode == "columns") {
            if (colGroups.size > 1) return recurse(colGroups)
            if (rows.first.size > 1) {
                val maxGap = rows.second.maxOrNull() ?: 0
                val at = rows.second.indexOf(maxGap) + 1
                return recurse(listOf(rows.first.take(at).flatten(), rows.first.drop(at).flatten()))
            }
        } else {
            if (rows.first.size > 1) return recurse(rows.first)
            if (colGroups.size > 1) return recurse(colGroups)
        }
        return items.sortedWith(compareBy({ it.y0 }, { if (rtl) -it.x0 else it.x0 }))
    }

    // ---------------------------------------------------------------- filters
    private fun medD(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        return s[s.size shr 1]
    }

    private fun medHist(hist: IntArray, n: Int): Double {
        if (n <= 0) return 0.0
        var seen = 0
        var i = 0
        while (i < 256) {
            seen += hist[i]
            if (seen >= n / 2.0) return i.toDouble()
            i++
        }
        return 255.0
    }

    private fun ringContrast(gray: ByteArray, w: Int, h: Int, layer: Layer, c: Comp): Double {
        val ring = IntArray(256)
        var t = 0.0
        var n = 0
        var rn = 0
        for (y in max(0, c.y0 - 5) until min(h, c.y1 + 5)) {
            for (x in max(0, c.x0 - 5) until min(w, c.x1 + 5)) {
                val i = y * w + x
                if (layer.labels[i] == c.id) { t += gray[i].toInt() and 255; n++ }
                else if (layer.mask[i] == 0.toByte()) { ring[gray[i].toInt() and 255]++; rn++ }
            }
        }
        if (n == 0 || rn < 20) return Double.POSITIVE_INFINITY
        return abs(t / n - medHist(ring, rn))
    }

    /** กรอง "บรรทัด" ที่ไม่ใช่ตัวหนังสือจริง: เส้นบาง ความสูงไม่สม่ำเสมอ รูปทรงผิด คอนทราสต์ต่ำ */
    private fun validateLines(lines: List<Line>, gray: ByteArray, w: Int, h: Int, minInk: Int): List<Line> {
        val kept = ArrayList<Line>()
        for (L in lines) {
            val gl = L.glyphs
            if (gl.size < 3) { kept.add(L); continue }
            val why = ArrayList<String>()
            if (medD(gl.map { it.w.toDouble() / max(1, it.h) }) < 0.2) why.add("thin")
            val hs = gl.map { it.h.toDouble() }
            val mean = hs.average()
            val sd = sqrt(hs.sumOf { (it - mean) * (it - mean) } / hs.size)
            if (mean > 0 && sd / mean > 0.45) why.add("height")
            if (L.marks.size > 1.5 * gl.size) why.add("marks")
            val fill = medD(gl.map { it.area.toDouble() / max(1, it.w * it.h) })
            if (fill < 0.15 || fill > 0.92) why.add("shape")
            val aligned: Int
            if (L.angleDeg != 0f) {
                // เทียบการเรียงเส้นในเฟรมหมุน: พิกัด v ของศูนย์กลางตัวอักษรต้องเกาะเส้นเดียวกัน
                val th = Math.toRadians(L.angleDeg.toDouble())
                val sin = kotlin.math.sin(th); val cos = kotlin.math.cos(th)
                val vs = gl.map { c -> -((c.x0 + c.x1) / 2.0) * sin + ((c.y0 + c.y1) / 2.0) * cos }
                val mv = medD(vs)
                aligned = vs.count { abs(it - mv) <= 0.4 * L.h }
            } else {
                val mt = medD(gl.map { it.y0.toDouble() })
                val mb = medD(gl.map { it.y1.toDouble() })
                aligned = gl.count { abs(it.y0 - mt) <= 0.2 * L.h || abs(it.y1 - mb) <= 0.2 * L.h }
            }
            if (aligned < 0.5 * gl.size) why.add("align")

            // ชั้นระยะสีวัดคอนทราสต์มาด้วยระยะสีแล้ว ไม่ต้องวัดซ้ำด้วย luma รอบตัว
            val contrast: Double
            if (L.pol == "colorA") {
                contrast = Double.POSITIVE_INFINITY
            } else {
                val cons = ArrayList<Double>()
                val step = max(1, gl.size / 12)
                var k = 0
                while (k < gl.size) {
                    val c = ringContrast(gray, w, h, L.layer, gl[k])
                    if (c.isFinite()) cons.add(c)
                    k += step
                }
                contrast = if (cons.isEmpty()) Double.POSITIVE_INFINITY else medD(cons)
            }
            if (contrast < minInk) why.add("contrast")
            if (why.size >= 2 || contrast < 12) continue
            kept.add(L)
        }
        return kept
    }

    /** ตัดสิ่งรบกวน: บรรทัดที่มีตัวอักษรน้อย/ความสูงไม่สม่ำเสมอ เมื่อหน้านี้มีข้อความจริงอยู่แล้ว */
    private fun denoiseLines(lines: List<Line>): List<Line> {
        val maxGlyphs = lines.maxOfOrNull { it.glyphs.size } ?: 0
        if (maxGlyphs < 8) return lines
        return lines.filter { l ->
            if (l.glyphs.size < 3 || l.marks.size > 1.2 * l.glyphs.size) return@filter false
            val hs = l.glyphs.map { it.h.toDouble() }
            val mean = hs.average()
            if (mean <= 0) return@filter false
            val sd = sqrt(hs.sumOf { (it - mean) * (it - mean) } / hs.size)
            sd / mean <= 0.35
        }
    }

    // ---------------------------------------------------------------- repair / threshold
    private fun autoDarkThreshold(px: IntArray, gray: ByteArray, w: Int, h: Int, color: Int, tol: Int, minH: Int, maxH: Int, buf: Native.Buf?): Int? {
        val mask = colorMask(px, w * h, color, tol)
        val cc = connectedComponents(mask, w, h, "color", buf?.labelsA ?: IntArray(w * h), buf)
        val cls = classify(cc.comps, minH, maxH, w)
        val near = dilate(mask, w, h, 2)
        val hist = DoubleArray(256)
        var total = 0.0
        for (g in cls.glyphs) {
            for (y in max(0, g.y0 - 6) until min(h, g.y1 + 6)) {
                for (x in max(0, g.x0 - 6) until min(w, g.x1 + 6)) {
                    val i = y * w + x
                    if (near[i] == 0.toByte()) { hist[gray[i].toInt() and 255] += 1; total++ }
                }
            }
        }
        if (total <= 0) return null
        var seen = 0.0
        var median = 0
        while (median < 255 && (seen + hist[median]) < total / 2) { seen += hist[median]; median++ }
        return (median * 0.8).roundToInt()
    }

    /** ลบเส้นเข้มบางที่ทับตัวอักษรสว่าง (เกลี่ยสีจากสองข้างของเส้น) */
    private fun inpaintDarkLines(px: IntArray, w: Int, h: Int, darkT: Int, maxGap: Int, dir: String, gray0: ByteArray): IntArray {
        if (Native.ok) {
            val n = w * h
            val out = IntArray(n)
            Native.inpaint(
                px, out, ByteArray(n), gray0, w, h, dir != "h", dir != "v", darkT, maxGap,
                IntArray(n), ByteArray(n), ByteArray(max(w, h))
            )
            return out
        }
        val fringe = 1
        val out = px.copyOf()
        var first = true

        fun pass(alongX: Boolean) {
            val src = out.copyOf()
            val gray = if (first) gray0 else toGray(src)
            first = false
            val outer = if (alongX) h else w
            val inner = if (alongX) w else h

            fun at(a: Int, b: Int) = if (alongX) a * w + b else b * w + a

            val occ = ByteArray(inner)
            for (a in 0 until outer) {
                occ.fill(0)
                for (b in 0 until inner) {
                    if ((gray[at(a, b)].toInt() and 255) < darkT) {
                        val from = max(0, b - fringe)
                        val to = min(inner, b + fringe + 1)
                        for (k in from until to) occ[k] = 1
                    }
                }
                var b = 0
                while (b < inner) {
                    if (occ[b] == 0.toByte()) { b++; continue }
                    var end = b
                    while (end < inner && occ[end] != 0.toByte()) end++
                    if (b > 0 && end < inner && end - b <= maxGap + fringe * 2) {
                        val left = at(a, b - 1)
                        val right = at(a, end)
                        for (c in b until end) {
                            val t = (c - b + 1).toDouble() / (end - b + 1)
                            val i = at(a, c)
                            val lc = src[left]
                            val rc = src[right]
                            val r = (((lc shr 16) and 255) * (1 - t) + ((rc shr 16) and 255) * t).roundToInt().coerceIn(0, 255)
                            val g = (((lc shr 8) and 255) * (1 - t) + ((rc shr 8) and 255) * t).roundToInt().coerceIn(0, 255)
                            val bl = ((lc and 255) * (1 - t) + (rc and 255) * t).roundToInt().coerceIn(0, 255)
                            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
                        }
                    }
                    b = end
                }
            }
        }
        if (dir != "h") pass(true)
        if (dir != "v") pass(false)
        return out
    }

    // ---------------------------------------------------------------- morphology / fill
    fun dilate(m: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        if (r <= 0) return m.copyOf()
        if (Native.ok) {
            val out = ByteArray(w * h)
            Native.dilate(m, w, h, r, out, IntArray(w))
            return out
        }
        val t = ByteArray(w * h)
        val o = ByteArray(w * h)
        val neg = -1_000_000_000
        for (y in 0 until h) {
            var run = neg
            var i = y * w
            for (x in 0 until w) {
                if (m[i] != 0.toByte()) run = x
                if (x - run <= r) t[i] = 1
                i++
            }
            run = 1_000_000_000
            i = y * w + w - 1
            for (x in w - 1 downTo 0) {
                if (m[i] != 0.toByte()) run = x
                if (run - x <= r) t[i] = 1
                i--
            }
        }
        val runCol = IntArray(w) { neg }
        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (t[i] != 0.toByte()) runCol[x] = y
                if (y - runCol[x] <= r) o[i] = 1
                i++
            }
        }
        runCol.fill(1_000_000_000)
        i = w * h - 1
        for (y in h - 1 downTo 0) {
            for (x in w - 1 downTo 0) {
                if (t[i] != 0.toByte()) runCol[x] = y
                if (runCol[x] - y <= r) o[i] = 1
                i--
            }
        }
        return o
    }

    /** การกัดกร่อนแบบแยกแนวนอน/แนวตั้ง (คู่ของ dilate) — ใช้คู่กับ dilate เป็น closing */
    fun erode(m: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        if (r <= 0) return m.copyOf()
        if (Native.ok) {
            val out = ByteArray(w * h)
            Native.erode(m, w, h, r, out, IntArray(w))
            return out
        }
        // สำรอง Kotlin: นับหน้าต่างแนวนอนด้วยผลรวมเลื่อน แล้วแนวตั้งแบบเดียวกัน (ขอบนอกระยะ r = 0)
        val t = ByteArray(w * h)
        val o = ByteArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0
            for (x in 0..min(w - 1, r)) sum += m[row + x].toInt()
            for (x in 0 until w) {
                val lo = max(0, x - r); val hi = min(w - 1, x + r)
                if (hi - lo == 2 * r && sum == hi - lo + 1) t[row + x] = 1
                val rem = x - r
                if (rem >= 0) sum -= m[row + rem].toInt()
                val add = x + r + 1
                if (add < w) sum += m[row + add].toInt()
            }
        }
        val colSum = IntArray(w)
        for (x in 0 until w) {
            var sum = 0
            for (y in 0..min(h - 1, r)) sum += t[y * w + x].toInt()
            for (y in 0 until h) {
                val lo = max(0, y - r); val hi = min(h - 1, y + r)
                if (hi - lo == 2 * r && sum == hi - lo + 1) o[y * w + x] = 1
                val rem = y - r
                if (rem >= 0) sum -= t[rem * w + x].toInt()
                val add2 = y + r + 1
                if (add2 < h) sum += t[add2 * w + x].toInt()
                colSum[x] = sum
            }
        }
        return o
    }

    // บัฟเฟอร์ชั่วคราวของการเติมไร้รอยต่อ ใช้ซ้ำข้ามบล็อก (โตขึ้นตามขนาดใหญ่สุดที่เจอ)
    private var fsAcc: FloatArray? = null
    private var fsAcc2: FloatArray? = null
    private var fsDil: ByteArray? = null
    private var fsRun: IntArray? = null
    private val fsLock = Any()

    /** เติมลบแบบฮาร์มอนิก (ไร้รอยต่อบนไล่เฉด/แผงโปร่งแสง): native เป็นหลัก, Kotlin ทำ GS ซ้ำหลัง fillMasked */
    fun fillSeamless(px: IntArray, w: Int, h: Int, m: ByteArray) {
        if (Native.ok) {
            val n = w * h
            synchronized(fsLock) {
                if (fsAcc == null || fsAcc!!.size < n * 3) fsAcc = FloatArray(n * 3)
                if (fsAcc2 == null || fsAcc2!!.size < n * 3) fsAcc2 = FloatArray(n * 3)
                if (fsDil == null || fsDil!!.size < n) fsDil = ByteArray(n)
                if (fsRun == null || fsRun!!.size < w) fsRun = IntArray(w)
                Native.fillHarmonic(px, w, h, m, fsAcc!!, fsAcc2!!, 24, fsDil!!, fsRun!!)
            }
            return
        }
        fillMasked(px, w, h, m)
        // สำรอง: เกลี่ย Gauss-Seidel 12 รอบสลับทิศเฉพาะในมาสก์
        for (iter in 0 until 12) {
            val fwd = iter % 2 == 0
            for (yy in 0 until h) {
                val y = if (fwd) yy else h - 1 - yy
                for (xx in 0 until w) {
                    val x = if (fwd) xx else w - 1 - xx
                    val i = y * w + x
                    if (m[i] == 0.toByte()) continue
                    var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                    if (x > 0) { val c = px[i - 1]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; cnt++ }
                    if (x + 1 < w) { val c = px[i + 1]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; cnt++ }
                    if (y > 0) { val c = px[i - w]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; cnt++ }
                    if (y + 1 < h) { val c = px[i + w]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; cnt++ }
                    if (cnt == 0) continue
                    val old = px[i]
                    val nr = (((old shr 16) and 255) + (sr / cnt - ((old shr 16) and 255)) * 1.6).roundToInt().coerceIn(0, 255)
                    val ng = (((old shr 8) and 255) + (sg / cnt - ((old shr 8) and 255)) * 1.6).roundToInt().coerceIn(0, 255)
                    val nb = ((old and 255) + (sb / cnt - (old and 255)) * 1.6).roundToInt().coerceIn(0, 255)
                    px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }
    }

    /** เติมพิกเซลที่ถูกลบจากสองข้างของแถว (แนวนอน + แนวตั้ง) — เกลี่ยไล่เฉดพื้นได้ */
    fun fillMasked(px: IntArray, w: Int, h: Int, m: ByteArray) {
        if (Native.ok) {
            val n = w * h
            Native.fillMasked(px, w, h, m, FloatArray(n * 3), FloatArray(n))
            return
        }
        val acc = FloatArray(w * h * 3)
        val wt = FloatArray(w * h)

        fun pass(alongX: Boolean) {
            val outer = if (alongX) h else w
            val inner = if (alongX) w else h

            fun at(a: Int, b: Int) = if (alongX) a * w + b else b * w + a

            for (a in 0 until outer) {
                var b = 0
                while (b < inner) {
                    if (m[at(a, b)] == 0.toByte()) { b++; continue }
                    var e = b
                    while (e < inner && m[at(a, e)] != 0.toByte()) e++
                    val len = e - b
                    val hasL = b > 0
                    val hasR = e < inner
                    if (hasL || hasR) {
                        val lc = px[at(a, b - 1)]
                        val rc = if (hasR) px[at(a, e)] else 0
                        val wg = 1f / len
                        for (c in b until e) {
                            val idx = at(a, c)
                            val t = (c - b + 1).toFloat() / (len + 1)
                            for (k in 0..2) {
                                val lv = ((lc shr (16 - k * 8)) and 255).toFloat()
                                val v = when {
                                    hasL && hasR -> {
                                        val rv = ((rc shr (16 - k * 8)) and 255).toFloat()
                                        lv * (1 - t) + rv * t
                                    }
                                    hasL -> lv
                                    else -> ((rc shr (16 - k * 8)) and 255).toFloat()
                                }
                                acc[idx * 3 + k] += v * wg
                            }
                            wt[idx] += wg
                        }
                    }
                    b = e
                }
            }
        }
        pass(true)
        pass(false)
        for (i in 0 until w * h) {
            if (m[i] != 0.toByte() && wt[i] > 0f) {
                val r = (acc[i * 3] / wt[i]).roundToInt().coerceIn(0, 255)
                val g = (acc[i * 3 + 1] / wt[i]).roundToInt().coerceIn(0, 255)
                val b = (acc[i * 3 + 2] / wt[i]).roundToInt().coerceIn(0, 255)
                px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    // ---------------------------------------------------------------- 3D quad + homography

    /** แท็กสามมิติของบล็อก: มุมสี่เหลี่ยมของระนาบข้อความจากจุดสุดโต่งของมุมตัวอักษร + คะแนนเปอร์สเปกทีฟ */
    private fun tagQuad(b: Block) {
        var tlx = 0f; var tly = 0f; var sMin = Float.MAX_VALUE
        var brx = 0f; var bry = 0f; var sMax = -Float.MAX_VALUE
        var trx = 0f; var tryy = 0f; var dMax = -Float.MAX_VALUE
        var blx = 0f; var bly = 0f; var dMin = Float.MAX_VALUE
        var n = 0
        fun seen(x: Int, y: Int) {
            n++
            val sm = x + y; val df = x - y
            if (sm < sMin) { sMin = sm.toFloat(); tlx = x.toFloat(); tly = y.toFloat() }
            if (sm > sMax) { sMax = sm.toFloat(); brx = x.toFloat(); bry = y.toFloat() }
            if (df > dMax) { dMax = df.toFloat(); trx = x.toFloat(); tryy = y.toFloat() }
            if (df < dMin) { dMin = df.toFloat(); blx = x.toFloat(); bly = y.toFloat() }
        }
        for (l in b.lines) {
            for (c in l.glyphs) { seen(c.x0, c.y0); seen(c.x1, c.y0); seen(c.x0, c.y1); seen(c.x1, c.y1) }
            for (c in l.marks) { seen(c.x0, c.y0); seen(c.x1, c.y0); seen(c.x0, c.y1); seen(c.x1, c.y1) }
        }
        if (n < 4) return
        val q = floatArrayOf(tlx, tly, trx, tryy, brx, bry, blx, bly)
        // กันมุมซ้ำกัน (บล็อกเส้นเดียวสูง/แคบมาก)
        if (q.distinct().size < 8) return
        fun edge(ax: Float, ay: Float, bx: Float, by: Float): Float {
            val dx = bx - ax; val dy = by - ay
            return sqrt(dx * dx + dy * dy)
        }
        val top = edge(q[0], q[1], q[2], q[3]); val bot = edge(q[6], q[7], q[4], q[5])
        val left = edge(q[0], q[1], q[6], q[7]); val right = edge(q[2], q[3], q[4], q[5])
        val e1 = abs(top - bot) / max(1f, max(top, bot))
        val e2 = abs(left - right) / max(1f, max(left, right))
        b.quad = q
        b.persp = max(e1, e2)
    }

    /** ขยาย quad ออกจากจุดศูนย์กลางบล็อกทีละ pad พิกเซล (สำหรับขอบภาพ OCR) */
    private fun expandQuad(q: FloatArray, pad: Float): FloatArray {
        var cx = 0f; var cy = 0f
        for (i in 0 until 4) { cx += q[i * 2]; cy += q[i * 2 + 1] }
        cx /= 4; cy /= 4
        val out = FloatArray(8)
        for (i in 0 until 4) {
            val x = q[i * 2]; val y = q[i * 2 + 1]
            val dx = x - cx; val dy = y - cy
            val len = sqrt(dx * dx + dy * dy)
            if (len > 0.001f) {
                out[i * 2] = x + dx / len * pad * 1.4f
                out[i * 2 + 1] = y + dy / len * pad * 1.4f
            } else { out[i * 2] = x; out[i * 2 + 1] = y }
        }
        return out
    }

    /** แก้ homography (src 4 จุด -> dst 4 จุด) ด้วย Gaussian elimination 8x8 คืน h[9] แถวละ 3 ค่า h8=1 */
    fun solveHomography(src: FloatArray, dst: FloatArray): DoubleArray {
        val n = 8
        val m = Array(n) { DoubleArray(n + 1) }
        for (k in 0 until 4) {
            val x = src[k * 2].toDouble(); val y = src[k * 2 + 1].toDouble()
            val X = dst[k * 2].toDouble(); val Y = dst[k * 2 + 1].toDouble()
            val r0 = m[k * 2]; val r1 = m[k * 2 + 1]
            r0[0] = x; r0[1] = y; r0[2] = 1.0; r0[6] = -X * x; r0[7] = -X * y; r0[8] = X
            r1[3] = x; r1[4] = y; r1[5] = 1.0; r1[6] = -Y * x; r1[7] = -Y * y; r1[8] = Y
        }
        for (col in 0 until n) {
            var piv = col; var best = abs(m[col][col])
            for (r in col + 1 until n) { val v = abs(m[r][col]); if (v > best) { best = v; piv = r } }
            if (best < 1e-12) continue
            if (piv != col) { val t = m[col]; m[col] = m[piv]; m[piv] = t }
            val d = m[col][col]
            for (j in col..n) m[col][j] /= d
            for (r in 0 until n) {
                if (r != col && m[r][col] != 0.0) {
                    val f = m[r][col]
                    for (j in col..n) m[r][j] -= f * m[col][j]
                }
            }
        }
        val h = DoubleArray(9)
        for (i in 0 until n) h[i] = m[i][n]
        h[8] = 1.0
        return h
    }

    fun applyHomography(h: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val d = h[6] * x + h[7] * y + h[8]
        return Pair((h[0] * x + h[1] * y + h[2]) / d, (h[3] * x + h[4] * y + h[5]) / d)
    }

    // ---------------------------------------------------------------- OCR input
    /** ภาพขาวดำรายกล่อง (พื้นขาว ตัวดำ ไม่มีกรอบบอลลูน/เส้นที่ลบ) ให้ OCR อ่านง่าย
     *  บล็อกเอียง/เปอร์สเปกทีฟ: warp ผ่าน homography ของ quad สามมิติให้ข้อความตรงก่อนอ่าน
     *  แล้วปิดช่องว่างจากเส้น/เงาทับตัวอักษรด้วย closing r=2 */
    fun renderBlock(res: ScanResult, block: Block): Bitmap? {
        val w = res.w
        val h = res.h
        val layer = block.layer
        val lineH = quantile(block.lines.map { it.h }, 0.5).coerceAtLeast(1)
        val pad = 3
        val useWarp = block.quad != null && (block.angleDeg != 0f || block.persp > 0.10f)
        val bw: Int
        val bh: Int
        val srcIdx: IntArray
        if (!useWarp) {
            val x0 = max(0, block.x0 - pad)
            val y0 = max(0, block.y0 - pad)
            bw = min(w, block.x1 + pad) - x0
            bh = min(h, block.y1 + pad) - y0
            if (bw < 4 || bh < 4) return null
            srcIdx = IntArray(bw * bh)
            for (y in 0 until bh) {
                var idx = y * bw
                val gy = y0 + y
                for (x in 0 until bw) { srcIdx[idx] = gy * w + x0 + x; idx++ }
            }
        } else {
            val q = expandQuad(block.quad!!, pad.toFloat())
            fun elen(a: Int, b: Int): Float {
                val dx = q[b * 2] - q[a * 2]; val dy = q[b * 2 + 1] - q[a * 2 + 1]
                return sqrt(dx * dx + dy * dy)
            }
            bw = (((elen(0, 1) + elen(3, 2)) / 2f).roundToInt()).coerceAtLeast(4)
            bh = (((elen(0, 3) + elen(1, 2)) / 2f).roundToInt()).coerceAtLeast(4)
            if (bw < 4 || bh < 4) return null
            val unit = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
            val hm = solveHomography(unit, q)
            srcIdx = IntArray(bw * bh)
            for (oy in 0 until bh) {
                val v = (oy + 0.5) / bh
                for (ox in 0 until bw) {
                    val u = (ox + 0.5) / bw
                    val (sx, sy) = applyHomography(hm, u, v)
                    val xi = sx.roundToInt(); val yi = sy.roundToInt()
                    srcIdx[oy * bw + ox] = if (xi in 0 until w && yi in 0 until h) yi * w + xi else -1
                }
            }
        }

        val ids = ByteArray(layer.count + 1)
        for (l in block.lines) {
            for (c in l.glyphs) ids[c.id] = 1
            for (c in l.marks) ids[c.id] = 1
        }
        var keep = ByteArray(bw * bh)
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                val si = srcIdx[y * bw + x]
                if (si < 0 || ids[layer.labels[si]] == 0.toByte()) continue
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until bw && ny in 0 until bh) keep[ny * bw + nx] = 1
                }
            }
        }
        // ปิดช่องขาดจากเส้น/เงา/ตัวบังที่พาดตัวอักษร (closing)
        keep = erode(dilate(keep, bw, bh, 2), bw, bh, 2)
        val invert = !block.pol.startsWith("dark")
        fun valAt(si: Int): Int {
            val v = res.gray[si].toInt() and 255
            return if (invert) 255 - v else v
        }
        var ink = 0.0
        var nInk = 0
        var bg = 0.0
        var nBg = 0
        for (i in 0 until bw * bh) {
            val si = srcIdx[i]
            if (si < 0) continue
            if (keep[i] == 0.toByte()) { bg += valAt(si); nBg++ }
            else if (layer.mask[si] != 0.toByte()) { ink += valAt(si); nInk++ }
        }
        val lo = if (nInk > 0) ink / nInk else 0.0
        val hi = max(lo + 30, if (nBg > 0) bg / nBg else 255.0)
        val out = IntArray(bw * bh) { 0xFFFFFFFF.toInt() }
        val isColor = block.pol.startsWith("color")
        for (i in 0 until bw * bh) {
            val si = srcIdx[i]
            if (si < 0) continue
            if (isColor) {
                if (layer.mask[si] != 0.toByte() && ids[layer.labels[si]] != 0.toByte()) out[i] = 0xFF000000.toInt()
                else if (keep[i] != 0.toByte() && layer.mask[si] != 0.toByte()) out[i] = 0xFF000000.toInt()
            } else if (keep[i] != 0.toByte()) {
                val v = (((valAt(si) - lo) / (hi - lo)) * 255).roundToInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val src = Bitmap.createBitmap(out, bw, bh, Bitmap.Config.ARGB_8888)
        var scale = (48.0 / lineH).coerceIn(0.5, 4.0)
        val cap = 2200.0
        if (bw * scale + 40 > cap) scale = (cap - 40) / bw
        if (bh * scale + 40 > cap) scale = min(scale, (cap - 40) / bh)
        if (scale <= 0.1) { src.recycle(); return null }
        val border = 20
        val outW = (bw * scale).roundToInt() + border * 2
        val outH = (bh * scale).roundToInt() + border * 2
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFFFFFFFF.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, null, RectF(border.toFloat(), border.toFloat(), (outW - border).toFloat(), (outH - border).toFloat()), paint)
        src.recycle()
        return bmp
    }

    /** สร้างภาพพื้นหลังของกล่องที่ลบตัวอักษรเดิมแล้ว (ใช้เป็นพื้นหลัง TextView) */
    fun buildItem(px: IntArray, w: Int, h: Int, b: Block, text: String, eraseMode: String, eraseR: Int, boxPad: Int, seamless: Boolean = true): Built? {
        val bw = b.x1 - b.x0
        val bh = b.y1 - b.y0
        if (bw < 8 || bh < 8) return null
        val ex = (bw * boxPad / 100.0).roundToInt()
        val ey = (bh * boxPad / 100.0).roundToInt()
        val tx0 = max(0, b.x0 - ex)
        val ty0 = max(0, b.y0 - ey)
        val tx1 = min(w, b.x1 + ex)
        val ty1 = min(h, b.y1 + ey)
        val pad = 6 + eraseR
        val rx0 = max(0, tx0 - pad)
        val ry0 = max(0, ty0 - pad)
        val rx1 = min(w, tx1 + pad)
        val ry1 = min(h, ty1 + pad)
        val cw = rx1 - rx0
        val ch = ry1 - ry0
        if (cw < 12 || ch < 12) return null

        val src = b.layer.src
        val region = IntArray(cw * ch)
        for (y in 0 until ch) System.arraycopy(src, (ry0 + y) * w + rx0, region, y * cw, cw)

        val ids = ByteArray(b.layer.count + 1)
        for (l in b.lines) {
            for (c in l.glyphs) ids[c.id] = 1
            for (c in l.marks) ids[c.id] = 1
        }
        val mask = ByteArray(cw * ch)
        if (eraseMode == "box") {
            val bx0 = max(0, tx0 - rx0)
            val by0 = max(0, ty0 - ry0)
            val bx1 = min(cw, tx1 - rx0)
            val by1 = min(ch, ty1 - ry0)
            for (y in by0 until by1) for (x in bx0 until bx1) mask[y * cw + x] = 1
        } else {
            for (y in 0 until ch) {
                val gy = ry0 + y
                for (x in 0 until cw) {
                    val id = b.layer.labels[gy * w + rx0 + x]
                    if (id != 0 && ids[id] != 0.toByte()) mask[y * cw + x] = 1
                }
            }
        }
        val m2 = if (eraseR > 0) dilate(mask, cw, ch, eraseR) else mask
        if (seamless) fillSeamless(region, cw, ch, m2) else fillMasked(region, cw, ch, m2)

        val patch = Bitmap.createBitmap(region, cw, ch, Bitmap.Config.ARGB_8888)
        val ink = inkOf(src, w, b, ids)
        val bg = bgOf(src, w, h, b)
        val quadNorm = b.quad?.let { q ->
            FloatArray(8) { i ->
                val v = if (i % 2 == 0) (q[i] - rx0) / cw else (q[i] - ry0) / ch
                v.coerceIn(0f, 1f)
            }
        }
        return Built(Rect(rx0, ry0, rx1, ry1), text, bg, ink, patch, pad, quadNorm, b.persp)
    }

    /** สีตัวอักษรเดิม (มัธยฐาน) ใช้ตั้งสีคำแปลให้เหมือนต้นฉบับ */
    private fun inkOf(px: IntArray, w: Int, b: Block, ids: ByteArray): Int {
        val hr = IntArray(256); val hg = IntArray(256); val hb = IntArray(256)
        var n = 0
        for (y in b.y0 until b.y1) {
            for (x in b.x0 until b.x1) {
                val i = y * w + x
                if (ids[b.layer.labels[i]] == 0.toByte()) continue
                val c = px[i]
                hr[(c shr 16) and 255]++; hg[(c shr 8) and 255]++; hb[c and 255]++
                n++
            }
        }
        if (n == 0) return 0xFFFFFFFF.toInt()
        return (0xFF shl 24) or (medHist(hr, n).toInt() shl 16) or (medHist(hg, n).toInt() shl 8) or medHist(hb, n).toInt()
    }

    /** สีพื้นกรอบ (สำรองเมื่อสร้าง patch ไม่ได้) */
    private fun bgOf(px: IntArray, w: Int, h: Int, b: Block): Int {
        val hr = IntArray(256); val hg = IntArray(256); val hb = IntArray(256)
        var n = 0
        for (y in max(0, b.y0 - 6) until min(h, b.y1 + 6)) {
            for (x in max(0, b.x0 - 6) until min(w, b.x1 + 6)) {
                val inside = x >= b.x0 && x < b.x1 && y >= b.y0 && y < b.y1
                if (inside) continue
                val c = px[y * w + x]
                hr[(c shr 16) and 255]++; hg[(c shr 8) and 255]++; hb[c and 255]++
                n++
            }
        }
        if (n == 0) return 0xFFFFFFFF.toInt()
        return (0xFF shl 24) or (medHist(hr, n).toInt() shl 16) or (medHist(hg, n).toInt() shl 8) or medHist(hb, n).toInt()
    }
}
