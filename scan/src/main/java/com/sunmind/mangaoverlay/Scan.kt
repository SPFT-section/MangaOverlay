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
object Scan {
    // ---------------------------------------------------------------- entry
    fun run(px: IntArray, w: Int, h: Int, o: ScanOpts): ScanResult =
        if (o.polarity == "both") analyzeBoth(px, w, h, o) else analyze(px, w, h, o)

    private fun analyze(px: IntArray, w: Int, h: Int, o: ScanOpts): ScanResult {
        val gray = toGray(px)
        val lines = passLines(px, gray, w, h, o, 0, false)
        val blocks = dedupeBlocks(readingOrder(buildBlocks(lines, o.blockGap), o.order, o.rtl))
        return ScanResult(gray, w, h, blocks)
    }

    /** label map ต่อหนึ่งขั้วสี: ช่อง 0/1 ใช้บัฟเฟอร์ร่วม (ไม่มี GC) ช่องถัดไปจัดสรรใหม่ เพราะถูกอ้างพร้อมกันตอนรวมบรรทัด */
    private fun labelsFor(slot: Int, w: Int, h: Int): IntArray {
        if (Native.ok && slot <= 1) {
            val b = Native.buf(w, h)
            return if (slot == 0) b.labelsA else b.labelsB
        }
        return IntArray(w * h)
    }

    /**
     * หนึ่งรอบสแกน -> บรรทัดที่ผ่านการกรองแล้ว (ยังไม่จัดกลุ่มเป็นกล่อง)
     * slot0 = ช่อง label map แรกที่รอบนี้ใช้ ; ownMasks = สำเนา mask ของ Sauvola เพราะรอบถัดไปจะเขียนทับบัฟเฟอร์ร่วม
     */
    private fun passLines(px: IntArray, gray: ByteArray, w: Int, h: Int, o: ScanOpts, slot0: Int, ownMasks: Boolean): MutableList<Line> {
        val maxH = max(o.minH * 3, (w * o.maxHp / 100.0).roundToInt())
        var src = px
        val masks = HashMap<String, ByteArray>()
        val pols: List<String>

        if (o.polarity == "color") {
            pols = listOf("color")
            if (o.repair) {
                val darkT = if (o.autoDark) autoDarkThreshold(px, gray, w, h, o.textColor, o.tol, o.minH, maxH) ?: o.darkT else o.darkT
                // ลบเส้นเข้มทับได้เฉพาะเมื่อตัวอักษรสว่างกว่าเส้นชัดเจน
                if (luma(o.textColor) >= darkT + 60) {
                    src = inpaintDarkLines(px, w, h, darkT, o.maxGap, o.repairDir, gray)
                }
            }
            masks["color"] = colorMask(src, w * h, o.textColor, o.tol)
        } else {
            val win = max(25, (w / o.winDiv.toDouble()).roundToInt()) or 1
            val want = if (o.polarity == "dark" || o.polarity == "light") o.polarity else null
            val m = adaptiveMasks(gray, w, h, win, o.k, 12, want)
            pols = when (o.polarity) {
                "dark" -> listOf("dark")
                "light" -> listOf("light")
                else -> listOf("dark", "light")
            }
            if (pols.contains("dark") && m.first != null) masks["dark"] = if (ownMasks) m.first!!.copyOf() else m.first!!
            if (pols.contains("light") && m.second != null) masks["light"] = if (ownMasks) m.second!!.copyOf() else m.second!!
        }

        val active = pols.filter { masks[it] != null }
        // แต่ละขั้วสีใช้ label map ของตัวเอง เพราะถูกอ้างถึงพร้อมกันตอนรวมบรรทัด
        val labelOf = HashMap<String, IntArray>()
        active.forEachIndexed { i, pol -> labelOf[pol] = labelsFor(slot0 + i, w, h) }

        val ccCache = HashMap<String, CC>()
        // เติมตัวอักษรที่ถูกวัตถุกว้างบัง (พอร์ตจาก v6 completeMissing) : แก้ mask สีตรงๆ ก่อนกู้ตัวจาง
        // ผลแยกก้อนเก็บซ้ำได้เฉพาะเมื่อไม่มีขั้นกู้ตัวจางต่อ (ขั้นนั้นแยกก้อนใหม่เองอยู่แล้ว)
        if (o.complete && o.polarity == "color") {
            Complete.run(src, w, h, masks["color"]!!, o, maxH, labelOf["color"]!!).cc?.let {
                if (!o.faded) ccCache["color"] = it
            }
        }

        // กู้ตัวอักษรจางใต้เงา/หมอก (พอร์ตจาก Context Sequencer v6) : แก้ mask ตรงๆ ถ้า mask ไม่เปลี่ยนใช้ผลแยกก้อนซ้ำได้
        if (o.faded) {
            for (pol in active) {
                val eff = if (pol == "color") (if (luma(o.textColor) > 128) "light" else "dark") else pol
                Faded.extend(gray, w, h, masks[pol]!!, eff, o, maxH, labelOf[pol]!!)?.let { ccCache[pol] = it }
            }
        }

        val layers = HashMap<String, Layer>()
        val sets = ArrayList<GlyphSet>()
        for (pol in active) {
            val mask = masks[pol]!!
            val cc = ccCache[pol] ?: connectedComponents(mask, w, h, pol, labelOf[pol]!!)
            layers[pol] = Layer(mask, cc.labels, cc.comps.size, src)
            sets.add(classify(cc.comps, o.minH, maxH))
        }
        dropHoles(sets)

        var lines: MutableList<Line> = ArrayList()
        for (i in active.indices) {
            val pol = active[i]
            val layer = layers[pol] ?: continue
            lines.addAll(buildLines(sets[i], pol, maxH, o.lineGap, layer))
        }
        lines = lines.filter { it.glyphs.size + it.marks.size >= o.minParts }.toMutableList()
        lines = resolvePolarity(lines).toMutableList()
        if (o.validate) lines = validateLines(lines, gray, w, h, o.minInk).toMutableList()
        if (o.denoise) lines = denoiseLines(lines).toMutableList()
        return lines
    }

    /**
     * โหมดรวม (พอร์ตจาก analyzeBoth/combineBoth ของ v6): สแกน 3 รอบแล้วรวมเป็นชุดเดียว
     *  1) ตัวอักษรตามสีที่เลือก  2) ตัวเข้ม  3) ตัวใหญ่มาก (เสียงตะโกน/ชื่อตอน) หน้าต่างกว้างขึ้น เพดานความสูงสูงขึ้น
     * รันทีละรอบ เพราะบัฟเฟอร์ native ใช้ร่วมกัน ช้ากว่าโหมดปกติ ~2-3 เท่า
     */
    private fun analyzeBoth(px: IntArray, w: Int, h: Int, o: ScanOpts): ScanResult {
        val gray = toGray(px)
        val a = passLines(px, gray, w, h, o.copy(polarity = "color"), 0, true)
        val d = passLines(px, gray, w, h, o.copy(polarity = "dark"), 1, true)
        val big = o.copy(polarity = "dark", winDiv = 8, maxHp = max(o.maxHp, 25), minH = max(o.minH, 30), faded = false)
        val g = passLines(px, gray, w, h, big, 2, false)

        var lines: List<Line> = resolvePolarity(a + d)
        // เศษที่เล็กกว่าข้อความจริงมาก (จุดเล็กๆ ในภาพ) ตัดทิ้ง ; ตัวเข้มทั้งหน้ามักได้เศษเงา จึงต้องมีอย่างน้อย 5 ตัวเมื่อหน้านี้มีข้อความจริงอยู่แล้ว
        val real = lines.filter { it.glyphs.size >= 8 }
        if (real.isNotEmpty()) {
            val bigH = real.maxOf { it.h }
            lines = lines.filter { it.h >= 0.5 * bigH && (it.pol != "dark" || it.glyphs.size >= 5) }
        }
        // ตัวใหญ่: รับเฉพาะบรรทัดที่ไม่ทับกับที่เจอแล้ว และมีตัวอักษรอย่างน้อย 4 ตัว
        g.forEach { it.pol = "dark:big" }
        val huge = g.filter { l -> lines.none { K -> overlapX(K, l) > 0 && overlapY(K, l) > 0 } }
        val bigLines = huge.filter { it.glyphs.size >= 4 && it.h >= 40 }
        // จุดของ ! และเศษที่ตกอยู่ในกรอบของบรรทัดใหญ่ ให้เป็นส่วนของบรรทัดนั้น
        for (s in huge) {
            if (s in bigLines) continue
            val host = bigLines.firstOrNull { L ->
                s.h < 0.5 * L.h && s.x0 >= L.x0 - 0.1 * L.h && s.x1 <= L.x1 + 0.1 * L.h &&
                    s.y0 >= L.y0 - 0.1 * L.h && s.y1 <= L.y1 + 0.1 * L.h
            }
            if (host != null) { host.marks.addAll(s.glyphs); host.marks.addAll(s.marks) }
        }
        lines = lines + bigLines
        val blocks = dedupeBlocks(readingOrder(buildBlocks(lines, o.blockGap), o.order, o.rtl))
        return ScanResult(gray, w, h, blocks)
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
    internal fun adaptiveMasks(gray: ByteArray, w: Int, h: Int, win: Int, k: Double, minContrast: Int, want: String?, useNative: Boolean = true): Pair<ByteArray?, ByteArray?> {
        val wantD = want != "light"
        val wantL = want != "dark"
        if (useNative && Native.ok) {
            val b = Native.buf(w, h)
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
    internal class CC(val labels: IntArray, val comps: List<Comp>)

    internal fun connectedComponents(mask: ByteArray, w: Int, h: Int, pol: String, labels: IntArray, useNative: Boolean = true): CC {
        if (useNative && Native.ok) {
            val b = Native.buf(w, h)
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

    internal fun classify(comps: List<Comp>, minH: Int, maxH: Int): GlyphSet {
        val glyphs = ArrayList<Comp>()
        val marks = ArrayList<Comp>()
        for (c in comps) {
            if (c.area < 4 || c.h > maxH || c.w > maxH * 6) continue
            if (c.h >= minH) {
                val fill = c.area.toDouble() / (c.w * c.h)
                if (c.w.toDouble() / c.h > 12 || (fill < 0.08 && c.h > 20)) continue
                glyphs.add(c)
            } else if (c.w <= maxH) marks.add(c)
        }
        return GlyphSet(glyphs, marks)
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
            for (c in inner.glyphs + inner.marks) {
                grid.getOrPut(key(c.x0 / 64, c.y0 / 64)) { ArrayList() }.add(c)
            }
            val children = HashMap<Comp, MutableList<Comp>>()
            for (b in outer.glyphs) {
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

    internal fun quantile(values: List<Int>, q: Double): Int {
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

    internal fun buildLines(set: GlyphSet, pol: String, maxH: Int, lineGap: Double, layer: Layer): List<Line> {
        val g = set.glyphs.sortedBy { it.x0 }
        val uf = IntArray(g.size) { it }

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

        for (i in g.indices) {
            var j = i + 1
            while (j < g.size && g[j].x0 - g[i].x1 <= lineGap * maxH) {
                val a = g[i]
                val b = g[j]
                val small = min(a.h, b.h)
                val big = max(a.h, b.h)
                if (big <= small * 2.5 && overlapYComp(a, b) >= small * 0.5 && b.x0 - a.x1 <= lineGap * big) join(i, j)
                j++
            }
        }
        val groups = HashMap<Int, MutableList<Comp>>()
        for (i in g.indices) groups.getOrPut(find(i)) { ArrayList() }.add(g[i])
        val lines = groups.values.map { makeLine(it, pol, layer) }.toMutableList()

        // รวมแถวสระ/วรรณยุกต์ที่ตกเป็นบรรทัดแยก เข้ากับบรรทัดหลัก
        lines.sortByDescending { it.h }
        val dead = HashSet<Line>()
        for (i in lines.size - 1 downTo 1) {
            val s = lines[i]
            val covered = s.glyphs.sumOf { it.w.toLong() }.toDouble() / max(1, s.x1 - s.x0)
            val tiny = s.glyphs.size <= 2
            if (!tiny && covered >= 0.55) continue
            var best: Line? = null
            var bestGap = Double.MAX_VALUE
            for (j in 0 until i) {
                val L = lines[j]
                val gap = -overlapY(s, L).toDouble()
                if (s.h < L.h * (if (tiny) 0.85 else 0.6) &&
                    s.x0 >= L.x0 - 0.8 * L.h && s.x1 <= L.x1 + 0.8 * L.h &&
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
                if (cx < L.x0 - 0.8 * L.h || cx > L.x1 + 0.8 * L.h || cy < L.y0 - 0.6 * L.h || cy > L.y1 + 0.5 * L.h) continue
                val d = abs(cy - (L.y0 + L.y1) / 2.0)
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
            Block(sorted[0].pol, sorted, x0, y0, x1, y1, sorted[0].layer)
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
            val mt = medD(gl.map { it.y0.toDouble() })
            val mb = medD(gl.map { it.y1.toDouble() })
            val aligned = gl.count { abs(it.y0 - mt) <= 0.2 * L.h || abs(it.y1 - mb) <= 0.2 * L.h }
            if (aligned < 0.5 * gl.size) why.add("align")

            val cons = ArrayList<Double>()
            val step = max(1, gl.size / 12)
            var k = 0
            while (k < gl.size) {
                val c = ringContrast(gray, w, h, L.layer, gl[k])
                if (c.isFinite()) cons.add(c)
                k += step
            }
            val contrast = if (cons.isEmpty()) Double.POSITIVE_INFINITY else medD(cons)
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
    private fun autoDarkThreshold(px: IntArray, gray: ByteArray, w: Int, h: Int, color: Int, tol: Int, minH: Int, maxH: Int): Int? {
        val mask = colorMask(px, w * h, color, tol)
        val cc = connectedComponents(mask, w, h, "color", IntArray(w * h))
        val cls = classify(cc.comps, minH, maxH)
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

    // ---------------------------------------------------------------- OCR input
    /** ภาพขาวดำรายกล่อง (พื้นขาว ตัวดำ ไม่มีกรอบบอลลูน/เส้นที่ลบ) ให้ OCR อ่านง่าย */
    fun renderBlock(res: ScanResult, block: Block): Bitmap? {
        val w = res.w
        val h = res.h
        val layer = block.layer
        val lineH = quantile(block.lines.map { it.h }, 0.5).coerceAtLeast(1)
        val pad = 3
        val x0 = max(0, block.x0 - pad)
        val y0 = max(0, block.y0 - pad)
        val bw = min(w, block.x1 + pad) - x0
        val bh = min(h, block.y1 + pad) - y0
        if (bw < 4 || bh < 4) return null

        val ids = ByteArray(layer.count + 1)
        for (l in block.lines) {
            for (c in l.glyphs) ids[c.id] = 1
            for (c in l.marks) ids[c.id] = 1
        }
        val keep = ByteArray(bw * bh)
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                if (ids[layer.labels[(y + y0) * w + x + x0]] == 0.toByte()) continue
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until bw && ny in 0 until bh) keep[ny * bw + nx] = 1
                }
            }
        }
        val invert = !block.pol.startsWith("dark")
        fun valAt(x: Int, y: Int): Int {
            val v = res.gray[(y + y0) * w + x + x0].toInt() and 255
            return if (invert) 255 - v else v
        }
        var ink = 0.0
        var nInk = 0
        var bg = 0.0
        var nBg = 0
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                if (keep[y * bw + x] == 0.toByte()) { bg += valAt(x, y); nBg++ }
                else if (layer.mask[(y + y0) * w + x + x0] != 0.toByte()) { ink += valAt(x, y); nInk++ }
            }
        }
        val lo = if (nInk > 0) ink / nInk else 0.0
        val hi = max(lo + 30, if (nBg > 0) bg / nBg else 255.0)
        val out = IntArray(bw * bh) { 0xFFFFFFFF.toInt() }
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                val i = y * bw + x
                val gi = (y + y0) * w + x + x0
                if (block.pol == "color") {
                    if (layer.mask[gi] != 0.toByte() && ids[layer.labels[gi]] != 0.toByte()) out[i] = 0xFF000000.toInt()
                } else if (keep[i] != 0.toByte()) {
                    val v = (((valAt(x, y) - lo) / (hi - lo)) * 255).roundToInt().coerceIn(0, 255)
                    out[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
        }
        val src = Bitmap.createBitmap(out, bw, bh, Bitmap.Config.ARGB_8888)
        var scale = (40.0 / lineH).coerceIn(0.5, 4.0)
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
    fun buildItem(px: IntArray, w: Int, h: Int, b: Block, text: String, eraseMode: String, eraseR: Int, boxPad: Int): Built? {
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

        val mask = ByteArray(cw * ch)
        if (eraseMode == "box") {
            val bx0 = max(0, tx0 - rx0)
            val by0 = max(0, ty0 - ry0)
            val bx1 = min(cw, tx1 - rx0)
            val by1 = min(ch, ty1 - ry0)
            for (y in by0 until by1) for (x in bx0 until bx1) mask[y * cw + x] = 1
        } else {
            val ids = ByteArray(b.layer.count + 1)
            for (l in b.lines) {
                for (c in l.glyphs) ids[c.id] = 1
                for (c in l.marks) ids[c.id] = 1
            }
            for (y in 0 until ch) {
                val gy = ry0 + y
                for (x in 0 until cw) {
                    val id = b.layer.labels[gy * w + rx0 + x]
                    if (id != 0 && ids[id] != 0.toByte()) mask[y * cw + x] = 1
                }
            }
        }
        val m2 = if (eraseR > 0) dilate(mask, cw, ch, eraseR) else mask
        fillMasked(region, cw, ch, m2)

        val patch = Bitmap.createBitmap(region, cw, ch, Bitmap.Config.ARGB_8888)
        val ink = inkOf(src, w, b)
        val bg = bgOf(src, w, h, b)
        return Built(Rect(rx0, ry0, rx1, ry1), text, bg, ink, patch, pad)
    }

    /** สีตัวอักษรเดิม (มัธยฐาน) ใช้ตั้งสีคำแปลให้เหมือนต้นฉบับ */
    private fun inkOf(px: IntArray, w: Int, b: Block): Int {
        val hr = IntArray(256); val hg = IntArray(256); val hb = IntArray(256)
        var n = 0
        val ids = ByteArray(b.layer.count + 1)
        for (l in b.lines) {
            for (c in l.glyphs) ids[c.id] = 1
            for (c in l.marks) ids[c.id] = 1
        }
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
