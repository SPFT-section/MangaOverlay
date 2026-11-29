package com.sunmind.mangaoverlay

import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** กล่องข้อความที่สแกนเนอร์หาได้ : กรอบรวม + กรอบรายบรรทัด + ความสูงบรรทัดโดยทั่วไป */
class SeqBlock(val r: Rect, val lines: List<Rect>, val lh: Int)

/**
 * Context Sequencer (ส่วนคำนวณพิกเซลเขียนด้วย Zig = libseq.so, เรียกผ่าน JNI)
 *  - Zig: ตัดสีเฉพาะจุด (Sauvola) ทั้งตัวเข้ม/ตัวสว่าง + หาก้อนตัวอักษร (connected components)
 *  - Kotlin (ไฟล์นี้): จัดก้อนเป็นบรรทัด -> กล่อง เหมือนเวอร์ชันเว็บ (tools/context-sequencer)
 * ไม่มี libseq.so หรือหน่วยความจำไม่พอ = ready()/scan() คืน false/null แล้วผู้เรียกถอยไปใช้ ML Kit เหมือนเดิม
 */
object Seq {
    private const val MAX_OUT = 30000
    private const val MAX_PIXELS = 4_000_000
    private const val MIN_H = 8
    private const val MAX_H_PCT = 12.0
    private const val LINE_GAP = 1.2
    private const val BLOCK_GAP = 1.5
    private const val SAUVOLA_K = 0.2

    @Volatile private var loaded: Boolean? = null
    private var arena: ByteBuffer? = null

    @JvmStatic external fun nScan(buf: ByteBuffer, cap: Long, w: Int, h: Int, win: Int, k: Double, wantD: Int, wantL: Int, maxOut: Int): Int

    @Synchronized fun ready(): Boolean {
        loaded?.let { return it }
        val ok = try { System.loadLibrary("seq"); true } catch (e: Throwable) { false }
        loaded = ok
        return ok
    }

    // ------------------------------------------------------------------ โครงข้อมูล
    private interface Box { val x0: Int; val y0: Int; val x1: Int; val y1: Int }
    private class C(val area: Int, override val x0: Int, override val y0: Int, override val x1: Int, override val y1: Int) : Box {
        val w = x1 - x0; val h = y1 - y0
    }
    private class CSet(val glyphs: MutableList<C>, val marks: MutableList<C>)
    private class Ln(val pol: Int, val glyphs: MutableList<C>) : Box {
        val marks = ArrayList<C>()
        override var x0 = 0; override var y0 = 0; override var x1 = 0; override var y1 = 0
        var h = 0
        fun fit() {
            var a = Int.MAX_VALUE; var b = Int.MAX_VALUE; var c = 0; var d = 0
            for (g in glyphs) { a = min(a, g.x0); b = min(b, g.y0); c = max(c, g.x1); d = max(d, g.y1) }
            for (g in marks) { a = min(a, g.x0); b = min(b, g.y0); c = max(c, g.x1); d = max(d, g.y1) }
            x0 = a; y0 = b; x1 = c; y1 = d
        }
    }
    private class Blk(val pol: Int, val lines: List<Ln>, val x0: Int, val y0: Int, val x1: Int, val y1: Int)

    private class UF(n: Int) {
        val p = IntArray(n) { it }
        fun find(i0: Int): Int { var i = i0; while (p[i] != i) { p[i] = p[p[i]]; i = p[i] }; return i }
        fun join(a: Int, b: Int) { p[find(a)] = find(b) }
    }
    private fun <T> groupsOf(items: List<T>, uf: UF): List<MutableList<T>> {
        val m = LinkedHashMap<Int, MutableList<T>>()
        for ((i, it) in items.withIndex()) m.getOrPut(uf.find(i)) { ArrayList() }.add(it)
        return m.values.toList()
    }
    private fun quantile(a: List<Int>, q: Double): Int { val s = a.sorted(); return s[min(s.size - 1, (s.size * q).toInt())] }
    private fun overlapX(a: Box, b: Box) = min(a.x1, b.x1) - max(a.x0, b.x0)
    private fun overlapY(a: Box, b: Box) = min(a.y1, b.y1) - max(a.y0, b.y0)

    // ------------------------------------------------------------------ สแกน
    fun scan(px: IntArray, w: Int, h: Int): List<SeqBlock>? {
        if (!ready()) return null
        val n = w * h
        if (n <= 0 || n > MAX_PIXELS || px.size < n) return null
        val psz = ((w + 1) / 2).toLong() * ((h + 1) / 2) + 2
        val need = n * 11L + 16 + MAX_OUT * 40L + psz * 8 + 2_000_000L
        if (need > Int.MAX_VALUE) return null
        val buf = synchronized(this) {
            val cur = arena
            if (cur != null && cur.capacity() >= need) cur
            else ByteBuffer.allocateDirect(need.toInt()).order(ByteOrder.LITTLE_ENDIAN).also { arena = it }
        }
        synchronized(buf) {
            buf.clear()
            buf.asIntBuffer().put(px, 0, n)
            val win = max(25, Math.round(w / 24.0).toInt()) or 1
            val rc = nScan(buf, buf.capacity().toLong(), w, h, win, SAUVOLA_K, 1, 1, MAX_OUT)
            if (rc != 0) return null
            val off = (n * 4 + 15) and 15.inv()
            val nd = buf.getInt(off); val nl = buf.getInt(off + 4)
            fun read(start: Int, cnt: Int): List<C> = List(cnt) { i ->
                val p = start + i * 20
                C(buf.getInt(p), buf.getInt(p + 4), buf.getInt(p + 8), buf.getInt(p + 12) + 1, buf.getInt(p + 16) + 1)   // x1,y1 -> exclusive
            }
            val dark = read(off + 16, nd); val light = read(off + 16 + MAX_OUT * 20, nl)
            return group(dark, light, w)
        }
    }

    // ------------------------------------------------------------------ จัดกลุ่ม (พอร์ตจากเวอร์ชันเว็บ)
    private fun classify(comps: List<C>, minH: Int, maxH: Int): CSet {
        val glyphs = ArrayList<C>(); val marks = ArrayList<C>()
        for (c in comps) {
            if (c.area < 4 || c.h > maxH || c.w > maxH * 6) continue
            if (c.h >= minH) {
                val fill = c.area.toDouble() / (c.w * c.h)
                if (c.w.toDouble() / c.h > 12 || (fill < 0.08 && c.h > 20)) continue   // เส้นคั่น / กรอบ
                glyphs.add(c)
            } else if (c.w <= maxH) marks.add(c)   // จุด สระ วรรณยุกต์
        }
        return CSet(glyphs, marks)
    }

    /** ตัดรูภายในตัวอักษร (เช่น O, D, A) ที่โผล่มาในอีกขั้วสี */
    private fun dropHoles(sets: List<CSet>) {
        if (sets.size < 2) return
        val cell = 64; val dead = HashSet<C>()
        fun key(gx: Int, gy: Int) = (gx.toLong() shl 32) or (gy.toLong() and 0xffffffffL)
        fun inside(a: C, b: C) = a.x0 >= b.x0 && a.y0 >= b.y0 && a.x1 <= b.x1 && a.y1 <= b.y1 && a.w.toLong() * a.h < b.w.toLong() * b.h * 0.8
        for ((inner, outer) in listOf(sets[0] to sets[1], sets[1] to sets[0])) {
            val grid = HashMap<Long, MutableList<C>>()
            for (c in inner.glyphs + inner.marks) grid.getOrPut(key(c.x0 / cell, c.y0 / cell)) { ArrayList() }.add(c)
            for (b in outer.glyphs) {
                val found = ArrayList<C>()
                for (gy in (b.y0 / cell)..(b.y1 / cell)) for (gx in (b.x0 / cell)..(b.x1 / cell))
                    grid[key(gx, gy)]?.forEach { if (inside(it, b)) found.add(it) }
                if (found.isEmpty()) continue
                if (found.count { it.area >= 12 } >= 4) dead.add(b) else dead.addAll(found)   // ของข้างในเยอะ = ป้าย/ปุ่ม
            }
        }
        for (s in sets) { s.glyphs.removeAll(dead); s.marks.removeAll(dead) }
    }

    private fun makeLine(g: List<C>, pol: Int): Ln {
        val l = Ln(pol, g.toMutableList()); l.fit(); l.h = quantile(g.map { it.h }, 0.7); return l
    }

    private fun buildLines(set: CSet, pol: Int, maxH: Int): List<Ln> {
        val g = set.glyphs.sortedBy { it.x0 }; val uf = UF(g.size)
        for (i in g.indices) {
            var j = i + 1
            while (j < g.size && g[j].x0 - g[i].x1 <= LINE_GAP * maxH) {
                val a = g[i]; val b = g[j]; val small = min(a.h, b.h); val big = max(a.h, b.h)
                if (big <= small * 2.5 && overlapY(a, b) >= small * 0.5 && b.x0 - a.x1 <= LINE_GAP * big) uf.join(i, j)
                j++
            }
        }
        var lines = groupsOf(g, uf).map { makeLine(it, pol) }.sortedByDescending { it.h }.toMutableList()

        // รวมแถวสระ/วรรณยุกต์ที่ตกเป็นบรรทัดแยก เข้ากับบรรทัดหลัก
        val dead = HashSet<Ln>()
        for (i in lines.size - 1 downTo 1) {
            val s = lines[i]
            val covered = s.glyphs.sumOf { it.w }.toDouble() / (s.x1 - s.x0)
            val tiny = s.glyphs.size <= 2
            if (!tiny && covered >= 0.55) continue
            var best: Ln? = null; var bestGap = Int.MAX_VALUE
            for (j in 0 until i) {
                val l = lines[j]; val gap = -overlapY(s, l)
                if (s.h < l.h * (if (tiny) 0.85 else 0.6) && s.x0 >= l.x0 - 0.8 * l.h && s.x1 <= l.x1 + 0.8 * l.h && gap <= 0.3 * l.h && gap < bestGap) { best = l; bestGap = gap }
            }
            if (best != null) { best.marks.addAll(s.glyphs); dead.add(s) }
        }
        lines = lines.filter { it !in dead }.toMutableList()

        for (m in set.marks) {
            val cx = (m.x0 + m.x1) / 2.0; val cy = (m.y0 + m.y1) / 2.0
            var best: Ln? = null; var bestD = Double.MAX_VALUE
            for (l in lines) {
                if (cx < l.x0 - 0.8 * l.h || cx > l.x1 + 0.8 * l.h || cy < l.y0 - 0.6 * l.h || cy > l.y1 + 0.5 * l.h) continue
                val d = abs(cy - (l.y0 + l.y1) / 2.0)
                if (d < bestD) { best = l; bestD = d }
            }
            best?.marks?.add(m)
        }
        for (l in lines) l.fit()
        return lines
    }

    /** สองขั้วสีได้บรรทัดซ้อนกัน เก็บอันที่มีตัวอักษรมากกว่า */
    private fun resolvePolarity(lines: List<Ln>): List<Ln> {
        val kept = ArrayList<Ln>()
        fun area(r: Ln) = (r.x1 - r.x0).toLong() * (r.y1 - r.y0)
        for (l in lines.sortedWith(compareByDescending<Ln> { it.glyphs.size }.thenByDescending { area(it) })) {
            val clash = kept.any { k ->
                k.pol != l.pol && overlapX(k, l) > 0 && overlapY(k, l) > 0 &&
                    overlapX(k, l).toLong() * overlapY(k, l) > 0.4 * min(area(k), area(l))
            }
            if (!clash) kept.add(l)
        }
        return kept
    }

    private fun buildBlocks(lines: List<Ln>): List<Blk> {
        val ls = lines.sortedBy { it.y0 }; val uf = UF(ls.size)
        for (i in ls.indices) for (j in i + 1 until ls.size) {
            val a = ls[i]; val b = ls[j]
            if (a.pol != b.pol) continue
            val small = min(a.h, b.h); val big = max(a.h, b.h); val gap = b.y0 - a.y1
            val minWidth = min(a.x1 - a.x0, b.x1 - b.x0)
            if (big <= small * 1.8 && gap <= BLOCK_GAP * big && gap >= -0.5 * small && overlapX(a, b) >= 0.25 * minWidth) uf.join(i, j)
        }
        return groupsOf(ls, uf).map { items ->
            val s = items.sortedBy { it.y0 }
            Blk(s[0].pol, s, s.minOf { it.x0 }, s.minOf { it.y0 }, s.maxOf { it.x1 }, s.maxOf { it.y1 })
        }
    }

    private fun cv(a: List<Int>): Double {
        val m = a.sum().toDouble() / a.size
        return sqrt(a.sumOf { (it - m) * (it - m) } / a.size) / m
    }

    private fun group(dark: List<C>, light: List<C>, w: Int): List<SeqBlock> {
        val maxH = max(MIN_H * 3, Math.round(w * MAX_H_PCT / 100.0).toInt())
        val sets = listOf(classify(dark, MIN_H, maxH), classify(light, MIN_H, maxH))
        dropHoles(sets)
        var lines = (buildLines(sets[0], 0, maxH) + buildLines(sets[1], 1, maxH)).filter { it.glyphs.size + it.marks.size >= 2 }
        lines = resolvePolarity(lines)
        // กรองสิ่งรบกวน: เมื่อภาพมีข้อความจริงแล้ว (บรรทัดที่ยาว >= 8 ตัว) ทิ้งบรรทัดที่ไม่เหมือนข้อความ
        if ((lines.maxOfOrNull { it.glyphs.size } ?: 0) >= 8)
            lines = lines.filter { it.glyphs.size >= 3 && it.marks.size <= 1.2 * it.glyphs.size && cv(it.glyphs.map { g -> g.h }) <= 0.35 }
        return buildBlocks(lines).map { b ->
            SeqBlock(Rect(b.x0, b.y0, b.x1, b.y1), b.lines.map { Rect(it.x0, it.y0, it.x1, it.y1) }, quantile(b.lines.map { it.h }, 0.5))
        }
    }
}
