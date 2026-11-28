package com.sunmind.mangaoverlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Context Sequencer (พอร์ตจาก Context_Sequencer_v2.html) — Kotlin ล้วน ไม่พึ่ง Android
 * ภาพ -> ตัวอักษร (Sauvola + connected components) -> บรรทัด -> กล่อง -> ลำดับการอ่าน (XY-cut)
 * ใช้ 3 อย่าง: (1) หากล่องข้อความที่ ML Kit มองไม่เห็น (2) เรียงลำดับอ่านของกล่องทั้งหน้า (3) ขอบเขตตัวอักษรจริงของกล่อง
 * ตัดออกจากต้นฉบับ: โหมดเลือกสีเอง / ลบเส้นทับ / เติมตัวที่ถูกบัง (ต้องให้ผู้ใช้ชี้สี) ; เก็บเฉพาะโหมดอัตโนมัติ
 */
object Seq {
    class Opt(
        val minH: Int = 8,            // ความสูงตัวอักษรขั้นต่ำ (px ของภาพที่วิเคราะห์)
        val maxHPct: Int = 12,        // ความสูงสูงสุด % ของความกว้างภาพ
        val k: Double = 0.2,          // Sauvola k
        val minParts: Int = 2,
        val lineGap: Double = 1.2,
        val blockGap: Double = 1.5,
        val faded: Boolean = true,
        val denoise: Boolean = true,
        val rtl: Boolean = false,
        val columns: Boolean = false
    )

    class C(val id: Int, val pol: Int, var area: Int, var x0: Int, var y0: Int, var x1: Int, var y1: Int) {
        val w get() = x1 - x0
        val h get() = y1 - y0
    }

    /** กรอบทั่วไป (x1,y1 exclusive) */
    open class R(var x0: Int, var y0: Int, var x1: Int, var y1: Int) {
        val w get() = x1 - x0
        val h get() = y1 - y0
    }

    class Line(val pol: Int, val glyphs: List<C>, val marks: MutableList<C> = ArrayList()) : R(0, 0, 0, 0) {
        var lh = 0
        init { refresh(); lh = quantile(glyphs.map { it.h }, 0.7) }
        fun refresh() { val b = box(glyphs + marks); x0 = b[0]; y0 = b[1]; x1 = b[2]; y1 = b[3] }
    }

    class Block(val pol: Int, val lines: List<Line>, b: IntArray) : R(b[0], b[1], b[2], b[3]) {
        val lineH get() = quantile(lines.map { it.lh }, 0.5)
    }

    class Result(val blocks: List<Block>, val w: Int, val h: Int, val noise: Int, val extended: Int)

    // ---------- ตัวช่วย ----------
    private fun quantile(a: List<Int>, q: Double): Int {
        if (a.isEmpty()) return 0
        val s = a.sorted(); return s[min(s.size - 1, (s.size * q).toInt())]
    }

    private fun box(items: List<R2>): IntArray {
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = 0; var y1 = 0
        for (c in items) { x0 = min(x0, c.l); y0 = min(y0, c.t); x1 = max(x1, c.r); y1 = max(y1, c.b) }
        return intArrayOf(x0, y0, x1, y1)
    }

    @JvmName("boxC") private fun box(items: List<C>) = box(items.map { R2(it.x0, it.y0, it.x1, it.y1) })
    @JvmName("boxL") private fun box(items: Collection<Line>) = box(items.map { R2(it.x0, it.y0, it.x1, it.y1) })

    private class R2(val l: Int, val t: Int, val r: Int, val b: Int)

    private fun ovX(a: R, b: R) = min(a.x1, b.x1) - max(a.x0, b.x0)
    private fun ovY(a: R, b: R) = min(a.y1, b.y1) - max(a.y0, b.y0)
    private fun ovY(a: C, b: C) = min(a.y1, b.y1) - max(a.y0, b.y0)

    private class UF(n: Int) {
        val p = IntArray(n) { it }
        fun find(i: Int): Int { var x = i; while (p[x] != x) { p[x] = p[p[x]]; x = p[x] }; return x }
        fun join(a: Int, b: Int) { p[find(a)] = find(b) }
        fun <T> groups(items: List<T>): List<List<T>> {
            val m = LinkedHashMap<Int, MutableList<T>>()
            items.forEachIndexed { i, it -> m.getOrPut(find(i)) { ArrayList() }.add(it) }
            return m.values.toList()
        }
    }

    // ---------- 1) ภาพ ----------
    private fun gray(px: IntArray) = IntArray(px.size) {
        val c = px[it]; (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
    }

    /** Sauvola ทั้งขั้วเข้ม/สว่างในรอบเดียว (integral image) ; คืน [dark, light] */
    private fun adaptive(g: IntArray, w: Int, h: Int, win: Int, k: Double, minContrast: Int = 12): Array<BooleanArray> {
        val iw = w + 1
        val s1 = LongArray(iw * (h + 1)); val s2 = LongArray(iw * (h + 1))
        for (y in 0 until h) {
            var r1 = 0L; var r2 = 0L
            for (x in 0 until w) {
                val p = g[y * w + x].toLong(); r1 += p; r2 += p * p
                s1[(y + 1) * iw + x + 1] = s1[y * iw + x + 1] + r1
                s2[(y + 1) * iw + x + 1] = s2[y * iw + x + 1] + r2
            }
        }
        val r = win shr 1
        val dark = BooleanArray(w * h); val light = BooleanArray(w * h)
        for (y in 0 until h) {
            val ya = max(0, y - r); val yb = min(h, y + r + 1)
            for (x in 0 until w) {
                val xa = max(0, x - r); val xb = min(w, x + r + 1)
                val n = ((xb - xa) * (yb - ya)).toDouble()
                val m = (s1[yb * iw + xb] - s1[ya * iw + xb] - s1[yb * iw + xa] + s1[ya * iw + xa]) / n
                val q = (s2[yb * iw + xb] - s2[ya * iw + xb] - s2[yb * iw + xa] + s2[ya * iw + xa]) / n
                val sd = sqrt(max(0.0, q - m * m)); val f = 1 + k * (sd / 128 - 1)
                val i = y * w + x; val v = g[i]
                if (v < m * f && m - v > minContrast) dark[i] = true
                val iv = 255 - v; val im = 255 - m
                if (iv < im * f && im - iv > minContrast) light[i] = true
            }
        }
        return arrayOf(dark, light)
    }

    class CC(val labels: IntArray, val comps: List<C>)

    /** Connected components 8 ทิศ (union-find 2 รอบ) */
    fun components(mask: BooleanArray, w: Int, h: Int, pol: Int): CC {
        val labels = IntArray(w * h)
        val parent = IntArray(((w + 1) shr 1) * ((h + 1) shr 1) + 2)
        var next = 1
        fun find(a0: Int): Int { var a = a0; while (parent[a] != a) { parent[a] = parent[parent[a]]; a = parent[a] }; return a }
        fun join(a0: Int, b0: Int): Int { val a = find(a0); val b = find(b0); return if (a < b) { parent[b] = a; a } else { if (b < a) parent[a] = b; b } }
        var i = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[i]) { i++; continue }
            var l = if (x > 0) labels[i - 1] else 0
            if (y > 0) {
                val up = i - w; val nn = labels[up]
                if (nn != 0) l = if (l != 0) join(l, nn) else nn
                else {
                    val nw = if (x > 0) labels[up - 1] else 0; val ne = if (x < w - 1) labels[up + 1] else 0
                    if (nw != 0) l = if (l != 0) join(l, nw) else nw
                    if (ne != 0) l = if (l != 0) join(l, ne) else ne
                }
            }
            if (l == 0) { l = next; parent[next] = next; next++ }
            labels[i] = l; i++
        }
        val ids = IntArray(next); val comps = ArrayList<C>()
        i = 0
        for (y in 0 until h) for (x in 0 until w) {
            val p = labels[i]
            if (p != 0) {
                val r = find(p); var id = ids[r]; val c: C
                if (id == 0) { id = comps.size + 1; ids[r] = id; c = C(id, pol, 0, x, y, x, y); comps.add(c) } else c = comps[id - 1]
                labels[i] = id; c.area++
                if (x < c.x0) c.x0 = x; if (x > c.x1) c.x1 = x; c.y1 = y
            }
            i++
        }
        for (c in comps) { c.x1++; c.y1++ }
        return CC(labels, comps)
    }

    private class Cls(val glyphs: MutableList<C>, val marks: MutableList<C>)

    private fun classify(comps: List<C>, minH: Int, maxH: Int): Cls {
        val gl = ArrayList<C>(); val mk = ArrayList<C>()
        for (c in comps) {
            if (c.area < 4 || c.h > maxH || c.w > maxH * 6) continue
            if (c.h >= minH) {
                val fill = c.area.toDouble() / (c.w * c.h)
                if (c.w.toDouble() / c.h > 12 || (fill < 0.08 && c.h > 20)) continue
                gl.add(c)
            } else if (c.w <= maxH) mk.add(c)
        }
        return Cls(gl, mk)
    }

    /** ตัดรูภายในตัวอักษร (O, D, A) ที่โผล่เป็นอีกขั้ว */
    private fun dropHoles(sets: List<Cls>) {
        if (sets.size < 2) return
        val cell = 64; val dead = HashSet<C>()
        for ((inner, outer) in listOf(sets[0] to sets[1], sets[1] to sets[0])) {
            val grid = HashMap<Long, MutableList<C>>()
            for (c in inner.glyphs + inner.marks) grid.getOrPut((c.x0 / cell).toLong() shl 32 or (c.y0 / cell).toLong()) { ArrayList() }.add(c)
            for (b in outer.glyphs) {
                val found = ArrayList<C>()
                for (gy in b.y0 / cell..b.y1 / cell) for (gx in b.x0 / cell..b.x1 / cell)
                    for (a in grid[gx.toLong() shl 32 or gy.toLong()] ?: continue)
                        if (a.x0 >= b.x0 && a.y0 >= b.y0 && a.x1 <= b.x1 && a.y1 <= b.y1 && a.w.toLong() * a.h < b.w.toLong() * b.h * 0.8) found.add(a)
                if (found.isEmpty()) continue
                if (found.count { it.area >= 12 } >= 4) dead.add(b) else dead.addAll(found)
            }
        }
        for (s in sets) { s.glyphs.removeAll(dead); s.marks.removeAll(dead) }
    }

    // ---------- 2) บรรทัด -> กล่อง -> ลำดับ ----------
    private fun buildLines(set: Cls, pol: Int, maxH: Int, lineGap: Double): List<Line> {
        val g = set.glyphs.sortedBy { it.x0 }; val uf = UF(g.size)
        for (i in g.indices) {
            var j = i + 1
            while (j < g.size && g[j].x0 - g[i].x1 <= lineGap * maxH) {
                val a = g[i]; val b = g[j]; val small = min(a.h, b.h); val big = max(a.h, b.h)
                if (big <= small * 2.5 && ovY(a, b) >= small * 0.5 && b.x0 - a.x1 <= lineGap * big) uf.join(i, j)
                j++
            }
        }
        var lines = uf.groups(g).map { Line(pol, it) }.sortedByDescending { it.lh }.toMutableList()
        // รวมแถวสระ/วรรณยุกต์ที่ตกเป็นบรรทัดแยก
        val dead = HashSet<Line>()
        for (i in lines.size - 1 downTo 1) {
            val s = lines[i]
            val covered = s.glyphs.sumOf { it.w }.toDouble() / max(1, s.x1 - s.x0)
            val tiny = s.glyphs.size <= 2
            if (!tiny && covered >= 0.55) continue
            var best: Line? = null; var bestGap = Int.MAX_VALUE
            for (j in 0 until i) {
                val L = lines[j]; val gap = -ovY(s, L)
                if (s.lh < L.lh * (if (tiny) 0.85 else 0.6) && s.x0 >= L.x0 - 0.8 * L.lh && s.x1 <= L.x1 + 0.8 * L.lh && gap <= 0.3 * L.lh && gap < bestGap) { best = L; bestGap = gap }
            }
            if (best != null) { best.marks.addAll(s.glyphs); dead.add(s) }
        }
        lines = lines.filter { it !in dead }.toMutableList()
        for (m in set.marks) {
            val cx = (m.x0 + m.x1) / 2.0; val cy = (m.y0 + m.y1) / 2.0
            var best: Line? = null; var bestD = Double.MAX_VALUE
            for (L in lines) {
                if (cx < L.x0 - 0.8 * L.lh || cx > L.x1 + 0.8 * L.lh || cy < L.y0 - 0.6 * L.lh || cy > L.y1 + 0.5 * L.lh) continue
                val d = abs(cy - (L.y0 + L.y1) / 2.0)
                if (d < bestD) { best = L; bestD = d }
            }
            best?.marks?.add(m)
        }
        for (L in lines) L.refresh()
        return lines
    }

    /** สองขั้วได้บรรทัดซ้อนกัน เก็บอันที่มีตัวอักษรมากกว่า */
    private fun resolvePolarity(lines: List<Line>): List<Line> {
        val kept = ArrayList<Line>()
        fun area(r: R) = r.w.toLong() * r.h
        for (L in lines.sortedWith(compareByDescending<Line> { it.glyphs.size }.thenByDescending { area(it) })) {
            val clash = kept.any { K -> K.pol != L.pol && ovX(K, L) > 0 && ovY(K, L) > 0 && ovX(K, L).toLong() * ovY(K, L) > 0.4 * min(area(K), area(L)) }
            if (!clash) kept.add(L)
        }
        return kept
    }

    private fun buildBlocks(lines: List<Line>, blockGap: Double): List<Block> {
        val ls = lines.sortedBy { it.y0 }; val uf = UF(ls.size)
        for (i in ls.indices) for (j in i + 1 until ls.size) {
            val a = ls[i]; val b = ls[j]
            if (a.pol != b.pol) continue
            val small = min(a.lh, b.lh); val big = max(a.lh, b.lh); val gap = b.y0 - a.y1
            val minW = min(a.w, b.w)
            if (big <= small * 1.8 && gap <= blockGap * big && gap >= -0.5 * small && ovX(a, b) >= 0.25 * minW) uf.join(i, j)
        }
        return uf.groups(ls).map { g -> val s = g.sortedBy { it.y0 }; Block(s[0].pol, s, box(s)) }
    }

    /** Recursive XY-cut: ลำดับคงที่ ทั้งหน้าคอมิกและหลายคอลัมน์ ; ใช้กับกรอบอะไรก็ได้ (T ให้ตำแหน่งผ่าน get) */
    fun <T> order(items: List<T>, rect: (T) -> IntArray, columns: Boolean, rtl: Boolean): List<T> {
        if (items.size <= 1) return items
        class G<T>(val groups: List<List<T>>, val gaps: List<Int>)
        fun split(axis: Int): G<T> {
            val lo = axis; val hi = axis + 2
            val sorted = items.sortedBy { rect(it)[lo] }
            val groups = ArrayList<MutableList<T>>(); val gaps = ArrayList<Int>(); var end = Int.MIN_VALUE
            for (it in sorted) {
                val r = rect(it)
                if (groups.isEmpty() || r[lo] >= end) { if (groups.isNotEmpty()) gaps.add(r[lo] - end); groups.add(ArrayList()) }
                groups.last().add(it); end = max(end, r[hi])
            }
            return G(groups, gaps)
        }
        fun recurse(gs: List<List<T>>) = gs.flatMap { order(it, rect, columns, rtl) }
        val cols = split(0); val colGroups = if (rtl) cols.groups.reversed() else cols.groups
        val rows = split(1)
        if (columns) {
            if (colGroups.size > 1) return recurse(colGroups)
            if (rows.groups.size > 1) {
                val at = rows.gaps.indexOf(rows.gaps.max()) + 1
                return recurse(listOf(rows.groups.take(at).flatten(), rows.groups.drop(at).flatten()))
            }
        } else {
            if (rows.groups.size > 1) return recurse(rows.groups)
            if (colGroups.size > 1) return recurse(colGroups)
        }
        return items.sortedWith { a, b ->
            val ra = rect(a); val rb = rect(b)
            if (ra[1] != rb[1]) ra[1] - rb[1] else if (rtl) rb[0] - ra[0] else ra[0] - rb[0]
        }
    }

    // ---------- 3) กู้ตัวอักษรจางใต้เงา ----------
    private fun extendFaded(g: IntArray, w: Int, h: Int, mask: BooleanArray, pol: Int, o: Opt, maxH: Int, cc0: CC?): Int {
        val cc = cc0 ?: components(mask, w, h, pol)
        val lines = buildLines(classify(cc.comps, o.minH, maxH), pol, maxH, o.lineGap).filter { it.glyphs.size >= 4 }
        var added = 0
        for (L in lines) {
            val H = quantile(L.glyphs.map { it.h }, 0.5); val ext = 6 * H
            val bx0 = max(0, L.x0 - ext); val bx1 = min(w, L.x1 + ext)
            val by0 = max(0, (L.y0 - 0.15 * H).toInt()); val by1 = min(h, Math.ceil(L.y1 + 0.15 * H).toInt())
            val sw = bx1 - bx0; val sh = by1 - by0
            if (sw < 8 || sh < 4) continue
            val sub = IntArray(sw * sh) { g[(it / sw + by0) * w + it % sw + bx0] }
            val m = adaptive(sub, sw, sh, H * 3 / 2 or 1, 0.1, 5)[pol]
            val sc = components(m, sw, sh, pol)
            val mt = quantile(L.glyphs.map { it.y0 }, 0.5) - by0; val mb = quantile(L.glyphs.map { it.y1 }, 0.5) - by0
            val cands = sc.comps.filter { c -> abs(c.y0 - mt) <= 0.12 * H && abs(c.y1 - mb) <= 0.12 * H && c.h >= 0.7 * H && c.h <= 1.3 * H && c.w <= 1.3 * H && c.w >= 0.1 * H && c.area.toDouble() / (c.w * c.h) > 0.15 }
            fun take(c: C) { for (y in c.y0 until c.y1) for (x in c.x0 until c.x1) if (sc.labels[y * sw + x] == c.id) { mask[(y + by0) * w + x + bx0] = true; added++ } }
            var left = L.x0 - bx0; var right = L.x1 - bx0
            for (c in cands.sortedByDescending { it.x1 }) if (c.x1 <= left + 0.5 * c.w && left - c.x1 <= 0.5 * H) { take(c); left = min(left, c.x0) }
            for (c in cands.sortedBy { it.x0 }) if (c.x0 >= right - 0.5 * c.w && c.x0 - right <= 0.5 * H) { take(c); right = max(right, c.x1) }
        }
        return added
    }

    // ---------- วิเคราะห์ทั้งภาพ ----------
    /** px = ARGB ; คืนกล่องข้อความเรียงตามลำดับอ่าน (พิกัดของภาพที่ส่งเข้ามา) */
    fun analyze(px: IntArray, w: Int, h: Int, o: Opt = Opt()): Result {
        val g = gray(px)
        val maxH = max(o.minH * 3, (w * o.maxHPct / 100.0).roundToInt())
        val win = max(25, (w / 24.0).roundToInt()) or 1
        val m = adaptive(g, w, h, win, o.k)           // [0]=dark [1]=light
        var extended = 0
        if (o.faded) for (pol in 0..1) extended += extendFaded(g, w, h, m[pol], pol, o, maxH, null)
        val sets = (0..1).map { classify(components(m[it], w, h, it).comps, o.minH, maxH) }
        dropHoles(sets)
        var lines = (0..1).flatMap { buildLines(sets[it], it, maxH, o.lineGap) }.filter { it.glyphs.size + it.marks.size >= o.minParts }
        lines = resolvePolarity(lines)
        var noise = 0
        if (o.denoise && (lines.maxOfOrNull { it.glyphs.size } ?: 0) >= 8) {
            val n0 = lines.size
            fun cv(a: List<Int>): Double { val mu = a.average(); return if (mu == 0.0) 1.0 else sqrt(a.sumOf { (it - mu) * (it - mu) } / a.size) / mu }
            lines = lines.filter { it.glyphs.size >= 3 && it.marks.size <= 1.2 * it.glyphs.size && cv(it.glyphs.map { g -> g.h }) <= 0.35 }
            noise = n0 - lines.size
        }
        val blocks = order(buildBlocks(lines, o.blockGap), { intArrayOf(it.x0, it.y0, it.x1, it.y1) }, o.columns, o.rtl)
        return Result(blocks, w, h, noise, extended)
    }
}
