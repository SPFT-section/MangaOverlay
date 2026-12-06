package com.sunmind.mangaoverlay

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * เติมตัวอักษรที่ถูกวัตถุกว้างบัง (เกินที่ "ลบเส้นทับตัวอักษร" ซ่อมได้)
 * พอร์ตจาก Context_Sequencer_v6 (completeMissing / scanTemplate / occCore)
 *
 * หลักการ:
 *  1) เก็บแม่แบบจากตัวอักษรที่ชัดและไม่โดนบังในภาพเดียวกัน (ฟอนต์/ขนาดเดียวกัน)
 *  2) หาช่วงของบรรทัดที่มีวัตถุบัง แล้วลองวางแม่แบบทีละตัว
 *  3) แม่แบบที่ตรงกับเศษตัวอักษรที่ยังมองเห็น "เฉพาะพิกเซลที่ไม่ถูกบัง" จึงเติมส่วนที่ถูกบังด้วยแม่แบบนั้น
 *  ถ้าไม่มีเศษตัวอักษรให้ยืนยันเลย จะไม่เดาเติม
 *
 * ใช้เฉพาะโหมดตามสี (color) เพราะต้องรู้ว่า "พิกเซลที่ไม่ใช่ตัวอักษรแต่ต่างจากพื้น" คือวัตถุที่บัง
 * ทำงานด้วย Kotlin ล้วน (v6 ใช้เคอร์เนล Zig ช่วยตอนจับคู่แม่แบบ — ถ้าช้าไปค่อยย้ายลง zcore.zig ภายหลัง)
 */
internal object Complete {
    private class Tpl(val w: Int, val h: Int, val bits: ByteArray, val ink: Int, val dy: Int)
    private class Hit(val ox: Int, val oy: Int, val score: Double, val iou: Double, val fill: Int)
    private class Tie(val score: Double, val ink: Int)
    private class Info(val H: Int, val base: Int)

    /**
     * added  = จำนวนพิกเซลที่เติมเข้า mask
     * unsure = จำนวนตัวที่เติมแต่มีแม่แบบหน้าตาต่างกันได้คะแนนใกล้เคียงกัน (เศษที่เห็นแยกตัวอักษรไม่ออก)
     * cc     = ผลแยกก้อนของ mask เดิม ถ้า mask ไม่เปลี่ยน (ใช้ซ้ำได้) ไม่งั้น null
     */
    class Result(val added: Int, val unsure: Int, val cc: Scan.CC?)

    private fun medHist(hist: IntArray, len: Int): Int {
        if (len <= 0) return 0
        val idx = len shr 1
        var acc = 0
        for (v in 0 until 256) {
            acc += hist[v]
            if (acc > idx) return v
        }
        return 255
    }

    /** แก้ [mask] ตรงๆ (เติมพิกเซลที่ถูกบัง) — [px] ควรเป็นภาพที่ผ่านการลบเส้นแล้วถ้ามี */
    fun run(px: IntArray, w: Int, h: Int, mask: ByteArray, o: ScanOpts, maxH: Int, labels: IntArray): Result {
        val n = w * h
        // โหมด Kotlin ล้วนต้องใช้ label map ใหม่ที่เป็นศูนย์เสมอ ส่วน native ล้างให้เองทุกครั้ง
        val cc = Scan.connectedComponents(mask, w, h, "color", if (Native.ok) labels else IntArray(n))
        val cls = Scan.classify(cc.comps, o.minH, maxH)
        val layer = Layer(mask, cc.labels, cc.comps.size, IntArray(0))
        val lines = Scan.buildLines(cls, "color", maxH, o.lineGap, layer).filter { it.glyphs.size >= 3 }
        if (lines.isEmpty()) return Result(0, 0, cc)

        // สีพื้นหลังโดยประมาณ (มัธยฐานรอบตัวอักษร) -> สิ่งที่ต่างจากพื้นมากและไม่ใช่ตัวอักษร = วัตถุที่บัง
        val near2 = Scan.dilate(mask, w, h, 2)
        val near1 = Scan.dilate(mask, w, h, 1)
        val sh = Array(3) { IntArray(256) }
        var sn = 0
        for (L in lines) {
            for (y in max(0, L.y0 - 4) until min(h, L.y1 + 4)) {
                for (x in max(0, L.x0 - 4) until min(w, L.x1 + 4)) {
                    val i = y * w + x
                    if (near2[i] == 0.toByte()) {
                        val c = px[i]
                        sh[0][(c shr 16) and 255]++
                        sh[1][(c shr 8) and 255]++
                        sh[2][c and 255]++
                        sn++
                    }
                }
            }
        }
        val bg = IntArray(3) { if (sn > 0) medHist(sh[it], sn) else 0 }
        val bgT2 = 70 * 70

        // occ = พิกเซลที่ไม่ใช่ตัวอักษรแต่ต่างจากพื้นมาก ; core = occ ที่ไม่ติดขอบตัวอักษร (ไม่ใช่ขอบเรียบของตัวอักษรเอง)
        val occ = ByteArray(n)
        val core = ByteArray(n)
        for (i in 0 until n) {
            if (mask[i] != 0.toByte()) continue
            val c = px[i]
            val dr = ((c shr 16) and 255) - bg[0]
            val dg = ((c shr 8) and 255) - bg[1]
            val db = (c and 255) - bg[2]
            if (dr * dr + dg * dg + db * db > bgT2) {
                occ[i] = 1
                if (near1[i] == 0.toByte()) core[i] = 1
            }
        }

        // คลังแม่แบบ: ตัวอักษรที่ไม่โดนบังเลย
        val lib = ArrayList<Tpl>()
        val info = ArrayList<Info>(lines.size)
        for (L in lines) {
            val H = Scan.quantile(L.glyphs.map { it.h }, 0.5)
            val norm = L.glyphs.filter { it.h >= H * 0.85 && it.h <= H * 1.15 }
            val base = Scan.quantile(norm.map { it.y1 }, 0.5)
            info.add(Info(H, base))
            val wMed = Scan.quantile(norm.map { it.w }, 0.5)
            for (g in norm) {
                if (g.w > 1.6 * wMed) continue   // ตัวอักษรที่ติดกันเป็นก้อน ใช้เป็นแม่แบบไม่ได้
                var bad = 0
                var ink = 0
                val bits = ByteArray(g.w * g.h)
                for (y in g.y0 until g.y1) {
                    for (x in g.x0 until g.x1) {
                        val i = y * w + x
                        val b = if (cc.labels[i] == g.id) 1 else 0
                        bits[(y - g.y0) * g.w + x - g.x0] = b.toByte()
                        ink += b
                        bad += core[i].toInt()
                    }
                }
                if (g.w >= 0.2 * H && bad <= 0.1 * g.w * g.h && ink > 20 && lib.size < 80) {
                    lib.add(Tpl(g.w, g.h, bits, ink, g.y1 - base))
                }
            }
        }
        if (lib.isEmpty()) return Result(0, 0, cc)

        val added = ByteArray(n)
        var addedPx = 0
        var unsureN = 0

        for ((li, L) in lines.withIndex()) {
            val H = info[li].H
            val base = info[li].base
            if (H <= 0) continue
            val top = base - H
            val xa = max(0, floor(L.x0 - H.toDouble()).toInt())
            val xb = min(w, ceil(L.x1 + 1.6 * H).toInt())
            if (xb <= xa) continue

            // คอลัมน์ที่มีวัตถุบังพอสมควร (>= 40% ของความสูงตัวอักษร) แล้วรวมเป็นช่วง
            val hit = BooleanArray(w)
            for (x in xa until xb) {
                var cnt = 0
                for (y in max(0, top) until min(h, base)) cnt += core[y * w + x].toInt()
                hit[x] = cnt >= 0.4 * H
            }
            val spans = ArrayList<IntArray>()
            var x = xa
            while (x < xb) {
                if (!hit[x]) { x++; continue }
                var e = x + 1
                var last = x
                while (e < xb && e - last <= 3) { if (hit[e]) last = e; e++ }
                if (last + 1 - x >= 0.3 * H) spans.add(intArrayOf(x, last + 1))
                x = last + 1
            }

            val cands = lib.filter { abs(it.h - H) <= 0.12 * H }
            // ระยะห่างระหว่างตัวอักษรปกติ ใช้ล็อกตำแหน่งแม่แบบให้ชิดตัวข้างเคียง ไม่ให้เศษเล็กๆ ถูกจับคู่กับตัวผอม (เช่น I)
            val gs = L.glyphs.filter { it.w >= 0.2 * H }.sortedBy { it.x0 }
            val gaps = ArrayList<Int>()
            for (i in 1 until gs.size) {
                val g = gs[i].x0 - gs[i - 1].x1
                if (g >= 0 && g < 0.5 * H) gaps.add(g)
            }
            val sp = if (gaps.isNotEmpty()) Scan.quantile(gaps, 0.3).toDouble() else 0.08 * H
            val tol = max(3.0, 0.12 * H)
            val acc = ArrayList<IntArray>()   // ตัวที่เติมไปแล้ว [x0, x1]

            for (span in spans) {
                val a = span[0]
                val b = span[1]
                for (pass in 0 until 3) {
                    var best: Hit? = null
                    var bestT: Tpl? = null
                    val ties = ArrayList<Tie>()
                    val mid = (a + b) / 2.0
                    var left = Double.NEGATIVE_INFINITY
                    var right = Double.POSITIVE_INFINITY
                    for (g in gs) {
                        if (g.x1 <= mid) left = max(left, g.x1.toDouble())
                        if (g.x0 >= mid) right = min(right, g.x0.toDouble())
                    }
                    for (g in acc) left = max(left, g[1].toDouble())   // ตัวที่เติมไปแล้ว ถือเป็นตัวข้างเคียงทางซ้าย
                    if (left > b - 0.15 * H) break

                    for (t in cands) {
                        val ov = max(6, (t.w * 0.25).roundToInt())
                        val oxLo = max(0, a - t.w + ov)
                        val oxHi = min(w - t.w, b - ov)
                        for (r in scanTemplate(mask, added, occ, core, t, w, h, oxLo, oxHi, base, left, right, sp, tol)) {
                            ties.add(Tie(r.score, t.ink))
                            if (best == null || r.score > best.score) { best = r; bestT = t }
                        }
                    }
                    val bh = best ?: break
                    val t = bestT ?: break
                    for (ty in 0 until t.h) {
                        for (tx in 0 until t.w) {
                            val i = (bh.oy + ty) * w + bh.ox + tx
                            if (t.bits[ty * t.w + tx] != 0.toByte() && occ[i] != 0.toByte() && mask[i] == 0.toByte() && added[i] == 0.toByte()) {
                                added[i] = 1
                                addedPx++
                            }
                        }
                    }
                    acc.add(intArrayOf(bh.ox, bh.ox + t.w))
                    // ถ้ามีแม่แบบหน้าตาต่างกัน (ปริมาณหมึกต่างเกิน 8%) ได้คะแนนใกล้เคียงกัน แปลว่าเศษที่เห็นแยกตัวอักษรไม่ออก
                    if (ties.any { it.score >= 0.9 * bh.score && abs(it.ink - t.ink) > 0.08 * t.ink }) unsureN++
                }
            }
        }

        if (addedPx == 0) return Result(0, unsureN, cc)
        for (i in 0 until n) if (added[i] != 0.toByte()) mask[i] = 1
        return Result(addedPx, unsureN, null)
    }

    /** ลองวางแม่แบบ [t] ทุกตำแหน่งในช่วง [oxLo, oxHi] (เลื่อนแนวตั้ง ±1) คืนตำแหน่งที่ทับกับเศษที่เห็นได้เข้าเกณฑ์ */
    private fun scanTemplate(
        mask: ByteArray, added: ByteArray, occ: ByteArray, core: ByteArray, t: Tpl, w: Int, h: Int,
        oxLo: Int, oxHi: Int, base: Int, left: Double, right: Double, sp: Double, tol: Double
    ): List<Hit> {
        val out = ArrayList<Hit>()
        if (oxHi < oxLo) return out
        for (ox in oxLo..oxHi) {
            // ชิดตัวข้างเคียงด้านซ้าย หรือด้านขวา อย่างใดอย่างหนึ่ง
            val nearL = abs(ox - (left + sp)) <= tol
            val nearR = abs(ox + t.w - (right - sp)) <= tol
            if (!nearL && !nearR) continue
            for (dj in -1..1) {
                val oy = base + t.dy + dj - t.h
                if (oy < 0 || oy + t.h > h) continue
                var match = 0
                var miss = 0
                var extra = 0
                var fill = 0
                for (ty in 0 until t.h) {
                    var i = (oy + ty) * w + ox
                    var bi = ty * t.w
                    for (tx in 0 until t.w) {
                        val tb = t.bits[bi] != 0.toByte()
                        val m = mask[i] != 0.toByte() || added[i] != 0.toByte()
                        if (occ[i] != 0.toByte() && !m) {
                            if (tb && core[i] != 0.toByte()) fill++
                        } else if (tb && m) match++
                        else if (tb) extra++
                        else if (m) miss++
                        i++
                        bi++
                    }
                }
                val denom = match + miss + extra
                val iou = match.toDouble() / (if (denom == 0) 1 else denom)
                if (iou < 0.78 || match < 0.15 * t.ink || fill < 0.1 * t.ink) continue
                out.add(Hit(ox, oy, match - 1.5 * (miss + extra), iou, fill))
            }
        }
        return out
    }
}
